package com.suisheng.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.suisheng.player.data.PlaybackBootstrap
import com.suisheng.player.data.PlaylistCache
import com.suisheng.player.data.SettingsRepository
import com.suisheng.player.data.StorageReadiness
import com.suisheng.player.model.LibraryKind
import com.suisheng.player.model.Song
import com.suisheng.player.playback.PlaybackStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Best-effort "resume where you left off" after the head unit powers on.
 *
 * 6.3.1：车机上歌曲常在 U 盘里，开机后卷的挂载时间不可预测（十几秒到几十秒）。
 * 旧实现只等 4s + 5s 两次就放弃，且一开始读不到文件就把「上次播放」记录清空。
 * 现在改为：
 * - 先把 App 按设置照常打开（不再等续播结束才开界面）；
 * - 前台服务在后台最多等 [RESUME_TIMEOUT_MS]（90s），每 [POLL_INTERVAL_MS] 检查一次
 *   上次那首所在的存储卷是否挂载且文件可读；
 * - 就绪后发一次起播指令即停（以「指令已发出」为准，不再要求 1.5s 内真的出声）；
 * - 超时仍不可读：原样保留上次记录，直接结束，下次打开 App 或挂载后仍可恢复。
 *
 * Hard rule for this class: it must never be the reason the app crashes. Every step is
 * failure-tolerant, the foreground notification is entered defensively (Android 12+
 * can refuse the start and Android 14 requires the type to be explicit), and the
 * service always stops itself instead of lingering as a notification.
 */
class BootResumeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val settings by lazy { SettingsRepository(this) }
    private var foregroundReady = false
    private var workStarted = false

    override fun onCreate() {
        super.onCreate()
        runCatching { createChannel() }
        foregroundReady = enterForeground()
        if (!foregroundReady) {
            // Without a notification we cannot be a foreground service; leaving the
            // service alive would only risk a "did not call startForeground" ANR.
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundReady || workStarted) return START_NOT_STICKY
        workStarted = true
        scope.launch {
            runCatching { runBootWork() }
                .onFailure { android.util.Log.e(TAG, "boot resume failed", it) }
            shutdown()
        }
        return START_NOT_STICKY
    }

    private suspend fun runBootWork() {
        // 先照常打开 App / 回桌面，不再把界面压在这里等续播结束
        if (settings.bootOpenApp) launchMainActivity()
        if (settings.bootReturnHome && settings.bootAutoStart) {
            delay(1200)
            returnToHome()
        }

        if (PlaybackStateHolder.isPlaying) return
        if (!settings.autoResumePlayback) return
        waitAndResume(RESUME_TIMEOUT_MS)
    }

    /**
     * 等到「上次那首所在存储卷已就绪且文件可读」后再续播，最多等 [timeoutMs]。
     *
     * @return true 表示已把起播指令发出去（或别处已经在播/续播中）。
     */
    private suspend fun waitAndResume(timeoutMs: Long): Boolean {
        val library = settings.lastActiveLibrary
        val targetPath = settings.lastSongPath(library) ?: return false
        val readiness = StorageReadiness()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var songs: List<Song>? = null

        while (SystemClock.elapsedRealtime() < deadline) {
            if (PlaybackStateHolder.isPlaying || PlaybackStateHolder.resuming) return true
            if (readiness.songPathReady(targetPath)) {
                val list = songs ?: loadResumeSongs(library, targetPath).also { songs = it }
                val index = list.indexOfFirst { it.path == targetPath }
                if (index < 0) {
                    // 存储已就绪（必要时已完整扫描过）仍没有这首：不再空等，也不清记录
                    return false
                }
                PlaybackStateHolder.setActiveLibrary(library)
                // 按上次播放的曲目取索引，别用默认 0：服务接管前的那一瞬界面会读 holder
                PlaybackStateHolder.setPlaylist(list, index, library)
                if (PlaybackBootstrap.resumeIfNeeded(this, list, settings, library)) return true
            }
            delay(POLL_INTERVAL_MS)
        }
        return false
    }

    /**
     * 优先用缓存曲库（开机即可秒读）；缓存里没有上次那首时，才等存储就绪后做一次完整扫描。
     */
    private suspend fun loadResumeSongs(library: LibraryKind, targetPath: String): List<Song> =
        withContext(Dispatchers.IO) {
            if (library != LibraryKind.MUSIC) {
                return@withContext PlaylistCache.loadQueue(this@BootResumeService, library)
            }
            val cached = PlaybackBootstrap.loadCachedMusic(this@BootResumeService)
            if (cached.any { it.path == targetPath }) return@withContext cached
            val scan = PlaybackBootstrap.scanMusicLibrary(this@BootResumeService, settings)
            if (scan.complete && scan.songs.any { it.path == targetPath }) scan.songs else cached
        }

    private fun launchMainActivity() {
        // Android 10+ blocks background activity starts; this is expected to be a no-op
        // on most head units. It must not throw and take the process down.
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
        }.onFailure { android.util.Log.w(TAG, "cannot open app from background", it) }
    }

    private fun returnToHome() {
        runCatching {
            startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }.onFailure { android.util.Log.w(TAG, "cannot return to home", it) }
    }

    private fun shutdown() {
        runCatching {
            if (foregroundReady) {
                stopForegroundCompat()
                foregroundReady = false
            }
        }
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { stopForegroundCompat() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    /**
     * Enters the foreground state with an explicit service type. Returns false when the
     * platform refuses — the caller then stops instead of crashing.
     */
    private fun enterForeground(): Boolean {
        val notification = buildNotification()
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrElse {
            android.util.Log.e(TAG, "startForeground refused", it)
            false
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_boot),
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.boot_starting))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "BootResumeService"
        private const val CHANNEL_ID = "boot_resume"
        private const val NOTIFICATION_ID = 1002

        /** 等 U 盘等存储就绪的最长时间。 */
        private const val RESUME_TIMEOUT_MS = 90_000L
        /** 检查存储是否就绪的间隔：只读 prefs + stat 目标卷，开销很小。 */
        private const val POLL_INTERVAL_MS = 1_000L
    }
}

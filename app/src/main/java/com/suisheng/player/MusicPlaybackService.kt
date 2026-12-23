package com.suisheng.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.MediaStyleNotificationHelper
import com.suisheng.player.data.AutoMatchResult
import com.suisheng.player.data.CandidateFetch
import com.suisheng.player.data.EqSettings
import com.suisheng.player.data.LyricCandidate
import com.suisheng.player.data.MatchQuery
import com.suisheng.player.data.OnlineLibraryStore
import com.suisheng.player.data.OnlineMusicApi
import com.suisheng.player.data.PerSongLyricPrefs
import com.suisheng.player.data.PlaylistCache
import com.suisheng.player.data.RssFeedRepository
import com.suisheng.player.data.SettingsRepository
import com.suisheng.player.data.SongMatchPolicy
import com.suisheng.player.data.SongMetadataLoader
import com.suisheng.player.data.auth.PlatformAccounts
import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.lrc.LrcParser
import com.suisheng.player.lrc.LyricDocument
import com.suisheng.player.model.CoverReloadOutcome
import com.suisheng.player.model.CoverReloadResult
import com.suisheng.player.model.LibraryKind
import com.suisheng.player.model.LyricApplyOutcome
import com.suisheng.player.model.LyricCandidateSummary
import com.suisheng.player.model.LyricMatchPhase
import com.suisheng.player.model.LyricMatchResult
import com.suisheng.player.model.LyricMatchStatus
import com.suisheng.player.model.MatchMode
import com.suisheng.player.model.PlaybackMode
import com.suisheng.player.model.Song
import com.suisheng.player.model.SongMatchState
import com.suisheng.player.playback.AudioEffectController
import com.suisheng.player.playback.CarPlaylistPlayer
import com.suisheng.player.playback.MediaControlRecoveryPolicy
import com.suisheng.player.playback.PlaybackStateHolder
import com.suisheng.player.util.MediaPath
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MusicPlaybackService : MediaSessionService() {
    private var exoPlayer: ExoPlayer? = null

    /**
     * 生效中的 audio session id（`AudioManager.generateAudioSessionId()` 分配，并已
     * `ExoPlayer.setAudioSessionId()` 设给播放器）。0 = 没拿到，此时放弃音效。
     */
    private var audioSessionId: Int = 0

    /** 均衡器 / 低音增强控制器；只在第一次收到 [ACTION_APPLY_EQ] 时按需构造。 */
    private var audioEffects: AudioEffectController? = null

    private var sessionPlayer: CarPlaylistPlayer? = null
    private var mediaSession: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private val settings by lazy { SettingsRepository(this) }

    /** 每首歌的歌词偏好；切歌时把本曲的偏移灌进时间轴。 */
    private val perSongLyricPrefs by lazy { PerSongLyricPrefs(this) }
    private var playlist: List<Song> = emptyList()
    private var currentIndex = -1
    private var currentLines = emptyList<com.suisheng.player.model.LrcLine>()
    private var shuffleQueue = mutableListOf<Int>()
    private var saveTick = 0
    private var lastClusterMetadataKey = ""
    private val metadataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 封面重载在途标记：UI 状态与服务层各有一道闸，这里是最后一道，防同一缓存文件被并发写。 */
    private val coverReloadInFlight = AtomicBoolean(false)

    /**
     * 当前候选集（面板一屏 3 条）与它属于哪首歌。
     *
     * 只在主线程读（[applyMatch]），只在协程里写 —— 写之前都会先比对
     * `PlaybackStateHolder.currentSong?.path`，切歌后旧候选不会被误用。
     */
    private var matchCandidates: List<LyricCandidate> = emptyList()
    private var matchCandidatesSongPath: String? = null

    /** 候选搜索 / 探测共用的协程：后一次取消前一次（同一时刻只允许一条匹配链在跑）。 */
    private var matchJob: Job? = null

    /**
     * 「用这一版」在途标记。
     *
     * 与 [coverReloadInFlight] 同用途、不同粒度：它守的是 `.lrcx` 落盘链，后者守封面缓存。
     * 两者写的不是同一个文件，所以不互相阻塞 —— 但都要拿 `coverWriteLock`（封面那一段）。
     */
    private val matchApplyInFlight = AtomicBoolean(false)
    private val metadataLoader by lazy {
        SongMetadataLoader(
            applicationContext,
            cacheDir,
            settings,
            coverFetcher = com.suisheng.player.data.CoverArtFetcher(this),
            onlineMusicApi = OnlineMusicApi(settings, PlatformAccounts.get(applicationContext)),
            rssFeedRepository = RssFeedRepository(applicationContext, settings)
        )
    }
    private val onlineMusicApi by lazy { OnlineMusicApi(settings, PlatformAccounts.get(applicationContext)) }
    private val rssRepository by lazy { RssFeedRepository(this, settings) }
    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var foregroundStarted = false
    /**
     * 当前这首的进度是否写入「上次播放」记录（6.3.1）。
     *
     * 自动跳过不可播曲目（`skipUnplayableVip`）时置 false：一次读盘失败跳到下一首，
     * 不该把上次记住的歌与秒数覆盖成随机/下一首的 0 秒。
     */
    private var persistCurrent = true
    /** progressRunnable 上一帧的真实播放态，用来识别「用户按暂停」。 */
    private var lastTickPlaying = false
    private var playlistJob: Job? = null
    private val mediaButtonReceiver by lazy { ComponentName(this, CarMediaButtonReceiver::class.java) }
    private val mediaControlRecovery = MediaControlRecoveryPolicy()

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focus ->
        val player = exoPlayer ?: return@OnAudioFocusChangeListener
        when (focus) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (!player.isPlaying && playlist.isNotEmpty() && player.mediaItemCount > 0) {
                    runCatching { player.play() }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                runCatching { player.pause() }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                runCatching { player.pause() }
            }
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            val p = exoPlayer ?: return
            val song = playlist.getOrNull(currentIndex)
            if (p.isPlaying) {
                // 真正出声：续播已落地，用户也没有在暂停态
                PlaybackStateHolder.setResuming(false)
                PlaybackStateHolder.setUserPaused(false)
            } else if (lastTickPlaying && p.playbackState != Player.STATE_ENDED) {
                // 从「在播」变成「停住」：用户按了暂停（或失焦暂停），后台扫描不应再自动顶起
                PlaybackStateHolder.setUserPaused(true)
            }
            lastTickPlaying = p.isPlaying
            PlaybackStateHolder.update(song, p.isPlaying, p.currentPosition, currentLines, p.duration.coerceAtLeast(0L))
            runCatching { LyricsOverlayService.updateLyrics(applicationContext, PlaybackStateHolder.lyricState) }
            updateClusterMetadata(song, p.currentPosition)
            // 6.3.1：约 1 秒落一次盘（原来 3 秒），车机 ACC 直接断电时最多丢 1 秒左右
            if (++saveTick % 8 == 0) {
                persistProgress(song, p.currentPosition)
            }
            if (p.isPlaying && saveTick % 50 == 0) {
                acquireAudioFocus()
            }
            if (mediaControlRecovery.shouldRecover(
                    nowMs = SystemClock.elapsedRealtime(),
                    isPlaying = p.isPlaying,
                    sessionReady = mediaSession != null,
                )
            ) {
                reassertMediaControl()
            }
            handler.postDelayed(this, 120L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        runCatching {
            createChannel()
            PlaybackStateHolder.setPlayMode(settings.playMode)
            exoPlayer = ExoPlayer.Builder(this)
                .setRenderersFactory(
                    DefaultRenderersFactory(this).apply {
                        // Use the FFmpeg software decoder extension (media3-decoder-ffmpeg)
                        // for formats the device MediaCodec cannot handle — most importantly
                        // ALAC (Apple Lossless) m4a, which no Android device decodes in hardware.
                        // EXTENSION_RENDERER_MODE_ON only engages FfmpegAudioRenderer when the
                        // default MediaCodec renderer does not support the input format, so mp3/aac
                        // still use hardware decoding.
                        setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                        setEnableDecoderFallback(true)
                    }
                )
                .build()
                .apply {
                    // 倍速是「全局记住」的（05 §12 Q3）：播放器一建好就套用当前值，
                    // 否则重启后界面显示 1.5x 而实际还是 1.0x。
                    runCatching { setPlaybackSpeed(settings.playbackSpeed) }
                    addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) playNext(auto = true)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        android.util.Log.e(TAG, "ExoPlayer error", error)
                        handler.post { handlePlaybackFailure() }
                    }
                })
            }
            // 音效（均衡器）要挂到 ExoPlayer 的实际输出上，就必须共用同一个 audio session id：
            // 先让系统分配一个，再交给播放器。拿不到（0）就放弃音效 —— 播放本身不受影响。
            audioSessionId = runCatching {
                getSystemService(AudioManager::class.java)?.generateAudioSessionId() ?: 0
            }.getOrDefault(0)
            if (audioSessionId != 0) {
                // media3 1.2.1 的 ExoPlayer 接口有 setAudioSessionId(int)
                //（与已有的 ExoPlayer.Builder / DefaultRenderersFactory 同级，都是 @UnstableApi 用法）
                runCatching { exoPlayer?.setAudioSessionId(audioSessionId) }
            }
            // 播放器一就绪就把落盘的音效套用一次：否则「上次设好的 EQ」要等用户再点开面板
            // 才会生效，杀进程重进后第一首歌就没有音效。
            applyEqualizer()
            // Establish the media-session and hardware-button route before the
            // first foreground notification is built. This prevents a head unit
            // from seeing an ordinary notification first and assigning the
            // steering-wheel controls to another player.
            ensureMediaSession()
            registerMediaButtonReceiver()
        }.onFailure {
            android.util.Log.e(TAG, "onCreate failed", it)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val media3Result = super.onStartCommand(intent, flags, startId)
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
            reassertMediaControl()
            return if (playlist.isNotEmpty() || PlaybackStateHolder.songs.isNotEmpty()) {
                START_STICKY
            } else {
                media3Result
            }
        }
        return runCatching { handleStartCommand(intent) }.onFailure {
            android.util.Log.e(TAG, "onStartCommand failed", it)
            stopSelfSafely()
        }.getOrDefault(START_NOT_STICKY)
    }

    private fun handleStartCommand(intent: Intent?): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopSelfSafely()
            return START_NOT_STICKY
        }
        // 5.7.1（需求 6 方案 C+A）：冷启动预热。media3 的 MediaSession 只在
        // Service 起来时才 build()，而 Service 原先要等「Activity → 全库扫描结束」
        // 才被 startForegroundService 拉起，所以未进 App 时方向盘/蓝牙/语音
        // 根本没有一个可控制的会话。这里只把落盘队列恢复进内存 + 建会话，
        // **不播放、不建前台通知**，放在 ensureForeground() 之前早退。
        // 用户真正点播放时会走正常 action 转前台并常驻，不会多出一条常驻通知。
        if (action == ACTION_ENSURE_SESSION) {
            ensureMediaSession()
            restoreQueueForSession()
            return START_STICKY
        }

        // 队列空 + 曲库空时把服务收掉，避免常驻一个什么都不做的前台服务。
        // `ACTION_QUEUE_INSERT` 必须放行：用户把队列里最后一首删空、再点「撤销」时，
        // 队列此刻正好是空的 —— 走早退就等于这次撤销被服务直接丢掉，队列永远是空的。
        // `ACTION_RELOAD_COVER` 同理：宁可让方法自己判空并回报失败，也不要静默丢结果
        // 让播放页的加载态卡到超时。
        // 5 个匹配动作同样放行：它们都会自己判空并回报具体原因（NO_SONG / NO_CANDIDATE），
        // 静默丢掉会让播放页刚置上的「正在换…」永远停在忙碌态。
        if (!requiresForeground(action) && playlist.isEmpty() && PlaybackStateHolder.songs.isEmpty() &&
            action != ACTION_QUEUE_INSERT && action != ACTION_RELOAD_COVER &&
            action != ACTION_MATCH_SEARCH && action != ACTION_MATCH_PROBE &&
            action != ACTION_MATCH_APPLY && action != ACTION_MATCH_INSTRUMENTAL &&
            action != ACTION_MATCH_CLEAR
        ) {
            stopSelfSafely()
            return START_NOT_STICKY
        }

        ensureForeground()

        if (action in MEDIA_CONTROL_ACTIONS) {
            claimMediaControl()
        }

        when (action) {
            ACTION_PLAY_INDEX -> {
                val cmd = intent ?: return START_NOT_STICKY
                val index = cmd.getIntExtra(EXTRA_INDEX, 0)
                val seek = cmd.getLongExtra(EXTRA_SEEK, 0L)
                val targetPath = cmd.getStringExtra(EXTRA_PATH)?.takeIf { it.isNotBlank() }
                val library = cmd.libraryExtra()
                runWithPlaylist(cmd, library) { list ->
                    if (list.isNotEmpty()) {
                        val resolvedIndex = resolvePlayIndex(list, targetPath, index)
                        // 6.3.2：只有定位到的确实是目标曲目才套用上次进度；列表里找不到目标时
                        // 宁可从 0 播，也不能把上一首的秒数记到另一首歌上。
                        val matched = targetPath == null || list.getOrNull(resolvedIndex)?.path == targetPath
                        startPlaylist(list, resolvedIndex, if (matched) seek.coerceAtLeast(0L) else 0L, library)
                    } else if (playlist.isNotEmpty()) {
                        val resolvedIndex = resolvePlayIndex(playlist, targetPath, index)
                        val matched = targetPath == null || playlist.getOrNull(resolvedIndex)?.path == targetPath
                        playSongAt(resolvedIndex, if (matched) seek.coerceAtLeast(0L) else 0L)
                    }
                }
            }
            ACTION_TOGGLE -> {
                if (playlist.isEmpty()) {
                    runWithPlaylist(null) { list ->
                        if (list.isEmpty()) return@runWithPlaylist
                        startFromCachedQueue(list, resume = true)
                    }
                } else {
                    togglePlayPause()
                }
            }
            ACTION_PLAY -> {
                if (playlist.isEmpty()) {
                    runWithPlaylist(null) { list ->
                        if (list.isEmpty()) return@runWithPlaylist
                        startFromCachedQueue(list, resume = true)
                    }
                } else {
                    setPlaybackState(shouldPlay = true)
                }
            }
            ACTION_PAUSE -> setPlaybackState(shouldPlay = false)
            ACTION_NEXT -> {
                if (playlist.isEmpty()) {
                    runWithPlaylist(null) { list ->
                        if (list.isEmpty()) return@runWithPlaylist
                        startFromCachedQueue(list, shouldPlayNext = true)
                    }
                } else {
                    playNext()
                }
            }
            ACTION_PREV -> {
                if (playlist.isEmpty()) {
                    runWithPlaylist(null) { list ->
                        if (list.isEmpty()) return@runWithPlaylist
                        startFromCachedQueue(list, shouldPlayPrevious = true)
                    }
                } else {
                    playPrevious()
                }
            }
            ACTION_SET_MODE -> {
                val cmd = intent ?: return START_NOT_STICKY
                val mode = PlaybackMode.entries.getOrElse(cmd.getIntExtra(EXTRA_MODE, 0)) { PlaybackMode.SHUFFLE }
                setPlayMode(mode)
            }
            ACTION_SET_SPEED -> {
                val cmd = intent ?: return START_NOT_STICKY
                val speed = cmd.getFloatExtra(EXTRA_SPEED, 1.0f).coerceIn(0.5f, 2.5f)
                runCatching { exoPlayer?.setPlaybackSpeed(speed) }
            }
            ACTION_RESUME -> resumeLast()
            ACTION_SEEK -> {
                val cmd = intent ?: return START_NOT_STICKY
                val seek = cmd.getLongExtra(EXTRA_SEEK, 0L)
                runCatching { exoPlayer?.seekTo(seek.coerceAtLeast(0L)) }
            }
            // 「点某一句歌词」：seek 之后**保证起播**（暂停态也要开始唱这一句）。
            // 不拆成 SEEK + PLAY 两条指令：那两条之间有竞态，拿不到「同一帧内 seek 后起播」
            // 的原子性；PLAY 在队列为空时还会走「从落盘队列恢复」那条完全不同的分支。
            ACTION_SEEK_AND_PLAY -> {
                val cmd = intent ?: return START_NOT_STICKY
                val path = cmd.getStringExtra(EXTRA_PATH)
                // 已经切歌了：这条指令针对的是上一首，丢弃（否则会把新歌跳走）
                if (path != null && playlist.getOrNull(currentIndex)?.path != path) return START_NOT_STICKY
                val seek = cmd.getLongExtra(EXTRA_SEEK, 0L).coerceAtLeast(0L)
                runCatching {
                    val p = exoPlayer ?: return@runCatching
                    persistCurrent = true
                    PlaybackStateHolder.setUserPaused(false)
                    p.seekTo(seek)
                    if (!p.isPlaying) p.play()
                }
            }
            ACTION_MATCH_SEARCH -> searchAndPublishMatch()
            ACTION_MATCH_PROBE -> probeMatch()
            ACTION_MATCH_APPLY -> intent?.let { applyMatch(it) }
            ACTION_MATCH_INSTRUMENTAL -> {
                val cmd = intent ?: return START_NOT_STICKY
                setInstrumental(cmd.getIntExtra(EXTRA_VALUE, 1) == 1)
            }
            ACTION_MATCH_CLEAR -> clearMatch()
            ACTION_RELOAD_LYRICS -> intent?.let { reloadLyrics(it) }
            ACTION_RELOAD_COVER -> reloadCover()
            ACTION_QUEUE_JUMP -> {
                val cmd = intent ?: return START_NOT_STICKY
                val index = cmd.getIntExtra(EXTRA_INDEX, -1)
                // 越界直接忽略：面板刚删完一行就点跳转时可能出现这种瞬时错位
                if (index in playlist.indices) playSongAt(index)
            }
            ACTION_QUEUE_REMOVE -> {
                val cmd = intent ?: return START_NOT_STICKY
                removeFromQueue(cmd.getIntExtra(EXTRA_INDEX, -1))
            }
            ACTION_QUEUE_CLEAR -> clearQueue()
            ACTION_QUEUE_ADD -> {
                val cmd = intent ?: return START_NOT_STICKY
                addToQueue(readPlaylist(cmd)?.map { it.toSong() }.orEmpty())
            }
            ACTION_QUEUE_REMOVE_PATHS -> {
                val cmd = intent ?: return START_NOT_STICKY
                removePathsFromQueue(
                    cmd.getStringArrayListExtra(EXTRA_PATHS)?.toHashSet().orEmpty()
                )
            }
            ACTION_QUEUE_INSERT -> {
                val cmd = intent ?: return START_NOT_STICKY
                val index = cmd.getIntExtra(EXTRA_INDEX, 0)
                insertIntoQueue(index, readPlaylist(cmd)?.firstOrNull()?.toSong())
            }
            ACTION_APPLY_EQ -> applyEqualizer()
        }
        return if (playlist.isNotEmpty()) START_STICKY else START_NOT_STICKY
    }

    /**
     * 冷启动预热用的「只恢复队列」，与 `ACTION_PLAY_INDEX` 的恢复刻意分开：
     * 后者会立刻起播，预热绝不能出声（用户 Q7 拍板：恢复位置但不自动播放）。
     *
     * 队列来自上次落盘的快照，不触发全库扫描；扫描仍在后台照常跑，
     * 跑完由 MainActivity 用新列表覆盖，两者不互相阻塞。
     */
    private fun restoreQueueForSession() {
        metadataScope.launch {
            val library = settings.lastActiveLibrary
            val cached = runCatching {
                PlaylistCache.loadQueue(applicationContext, library)
            }.getOrDefault(emptyList<Song>())
            if (cached.isEmpty()) return@launch
            withContext(Dispatchers.Main) {
                // 6.3.2：起播 / 选歌已经先一步接管了队列（holder 或 service playlist 非空）时
                // 不再用旧队列覆盖——否则会把刚起播的列表和索引换回上一份快照。
                if (playlist.isNotEmpty() || PlaybackStateHolder.songs.isNotEmpty()) return@withContext
                playlist = cached
                val lastPath = settings.lastSongPath(library)
                currentIndex = resolvePlayIndex(cached, lastPath, 0)
                PlaybackStateHolder.setPlaylist(cached, currentIndex, library)
            }
        }
    }

    private fun requiresForeground(action: String?): Boolean {
        return when (action) {
            ACTION_SET_MODE, ACTION_SET_SPEED, ACTION_STOP,
            ACTION_APPLY_EQ, ACTION_RELOAD_COVER,
            ACTION_QUEUE_JUMP, ACTION_QUEUE_REMOVE, ACTION_QUEUE_CLEAR,
            ACTION_QUEUE_ADD, ACTION_QUEUE_REMOVE_PATHS, ACTION_QUEUE_INSERT,
            // 5 个匹配动作只做「搜元数据 / 探测 / 落盘 .lrcx」，不改变播放，不拉前台
            ACTION_MATCH_SEARCH, ACTION_MATCH_PROBE, ACTION_MATCH_APPLY,
            ACTION_MATCH_INSTRUMENTAL, ACTION_MATCH_CLEAR -> false
            else -> true
        }
    }

    private fun runWithPlaylist(
        intent: Intent?,
        library: LibraryKind? = intent?.libraryExtra(),
        block: (List<Song>) -> Unit
    ) {
        playlistJob?.cancel()
        playlistJob = metadataScope.launch {
            try {
                val list = withContext(Dispatchers.IO) { resolvePlaylist(intent, library) }
                withContext(Dispatchers.Main) {
                    runCatching { block(list) }.onFailure {
                        android.util.Log.e(TAG, "playback action failed", it)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e(TAG, "resolvePlaylist failed", e)
            }
        }
    }

    private fun resolvePlaylist(intent: Intent?, library: LibraryKind? = null): List<Song> {
        val resolvedLibrary = library ?: settings.lastActiveLibrary
        val candidates = buildList {
            PlaybackStateHolder.songs.takeIf { it.isNotEmpty() }?.let { add(it) }
            PlaylistCache.loadQueue(this@MusicPlaybackService, resolvedLibrary)
                .takeIf { it.isNotEmpty() }?.let { add(it) }
            if (resolvedLibrary == LibraryKind.MUSIC) {
                PlaylistCache.load(this@MusicPlaybackService).takeIf { it.isNotEmpty() }?.let { add(it) }
            }
            intent?.let { readPlaylist(it) }?.map { it.toSong() }?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        // 6.3.2：带目标路径的指令优先挑「确实包含这首歌」的列表。
        // 冷启动时 holder 里的旧队列、缓存曲库、可见列表互相可能顺序/集合不同，
        // 光凭调用方给的 index 落到别的列表上正好会播成另一首歌（还带着上次的秒数）。
        val wantedPath = intent?.getStringExtra(EXTRA_PATH)?.takeIf { it.isNotBlank() }
        return pickPlaylistForPath(candidates, wantedPath).orEmpty()
    }

    private fun Intent.libraryExtra(): LibraryKind {
        val raw = getStringExtra(EXTRA_LIBRARY) ?: return settings.lastActiveLibrary
        return runCatching { LibraryKind.valueOf(raw) }.getOrDefault(LibraryKind.MUSIC)
    }

    private fun startFromCachedQueue(
        list: List<Song>,
        resume: Boolean = false,
        shouldPlayNext: Boolean = false,
        shouldPlayPrevious: Boolean = false
    ) {
        if (list.isEmpty()) return
        if (playlist.isEmpty()) {
            val library = PlaybackStateHolder.activeLibrary
            val path = settings.lastSongPath(library)
            val index = path?.let { p -> list.indexOfFirst { it.path == p } }?.takeIf { it >= 0 } ?: 0
            val seek = if (resume) settings.lastPositionMs(library).coerceAtLeast(0L) else 0L
            startPlaylist(list, index, seek, library)
            if (shouldPlayNext) playNext()
            else if (shouldPlayPrevious) playPrevious()
            return
        }
        when {
            shouldPlayNext -> playNext()
            shouldPlayPrevious -> playPrevious()
        }
    }

    private fun ensureForeground() {
        if (foregroundStarted) return
        runCatching {
            startForegroundCompat(buildNotification(playlist.getOrNull(currentIndex)))
            foregroundStarted = true
        }.recoverCatching {
            // Older/odd builds reject the media-style notification (missing icon,
            // unsupported style). A bare notification still satisfies the contract.
            startForegroundCompat(
                NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle(getString(R.string.app_name))
                    .setContentText(getString(R.string.now_playing))
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setOngoing(true)
                    .build()
            )
            foregroundStarted = true
        }.onFailure {
            // Refused (background start restrictions on Android 12+). Keep running
            // without the foreground state rather than crashing here.
            android.util.Log.e(TAG, "ensureForeground failed", it)
        }
    }

    /**
     * Android 14 rejects a foreground service start whose type does not match the
     * manifest declaration, so the type has to be passed explicitly on Q+.
     */
    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopSelfSafely() {
        if (foregroundStarted) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
            foregroundStarted = false
        }
        stopSelf()
    }

    private fun resumeLast() {
        if (playlist.isEmpty()) return
        val library = PlaybackStateHolder.activeLibrary
        val path = settings.lastSongPath(library) ?: return
        val index = playlist.indexOfFirst { it.path == path }
        if (index >= 0) {
            playSongAt(index, settings.lastPositionMs(library).coerceAtLeast(0L))
        }
    }

    private fun setPlayMode(mode: PlaybackMode) {
        PlaybackStateHolder.setPlayMode(mode)
        settings.playMode = mode
        refillShuffleQueue()
    }

    private fun startPlaylist(list: List<Song>, index: Int, seekMs: Long = 0L, library: LibraryKind? = null) {
        playlist = list
        currentIndex = index.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        val resolvedLibrary = library ?: MediaPath.libraryKind(list.getOrNull(currentIndex)?.path)
        settings.lastActiveLibrary = resolvedLibrary
        when {
            PlaybackStateHolder.songs.isEmpty() ->
                PlaybackStateHolder.setPlaylist(list, currentIndex, resolvedLibrary)
            PlaybackStateHolder.songs === list ->
                PlaybackStateHolder.setCurrentIndex(currentIndex)
            else ->
                PlaybackStateHolder.setPlaylist(list, currentIndex, resolvedLibrary)
        }
        refillShuffleQueue()
        playSongAt(currentIndex, seekMs)
    }

    private fun playSongAt(index: Int, seekMs: Long = 0L, persist: Boolean = true) {
        if (index !in playlist.indices) {
            PlaybackStateHolder.setResuming(false)
            return
        }
        val song = playlist[index]
        if (MediaPath.isStream(song.path)) {
            metadataScope.launch {
                val streamUrl = resolveStreamUrl(song)
                if (streamUrl.isNullOrBlank()) {
                    handler.post { handleUnplayableSong(index) }
                    return@launch
                }
                handler.post { startPlaybackResolved(song, index, seekMs, streamUrl, persist) }
            }
            return
        }
        if (!songFileReadable(song)) {
            android.util.Log.e(TAG, "song not readable: ${song.path}")
            handleUnplayableSong(index)
            return
        }
        startPlaybackResolved(song, index, seekMs, null, persist)
    }

    private fun startPlaybackResolved(
        song: Song,
        index: Int,
        seekMs: Long,
        streamUrl: String?,
        persist: Boolean = true,
    ) {
        runCatching {
            acquireAudioFocus()
            currentIndex = index
            persistCurrent = persist
            PlaybackStateHolder.setUserPaused(false)
            val player = exoPlayer ?: return@runCatching
            val item = if (streamUrl != null) {
                buildMediaItem(song).buildUpon().setUri(streamUrl).build()
            } else {
                buildMediaItem(song)
            }
            player.setMediaItem(item, seekMs)
            player.prepare()
            player.play()

            lastClusterMetadataKey = ""
            PlaybackStateHolder.setCoverArt(null)
            currentLines = loadLocalLyrics(song)
            // 切歌即复位匹配链：取消在跑的搜索/探测、丢掉上一首的候选集，
            // 并把广播状态清成「这一首还没有结论」，否则播放页会拿着上一首的候选开面板。
            matchJob?.cancel()
            matchJob = null
            matchCandidates = emptyList()
            matchCandidatesSongPath = null
            handler.post { PlaybackStateHolder.setLyricMatchStatus(LyricMatchStatus(songPath = song.path)) }
            claimMediaControl()
            ensureForeground()
            updateNotification(song)
            handler.removeCallbacks(progressRunnable)
            handler.post(progressRunnable)
            persistProgress(song, seekMs)
            PlaybackStateHolder.update(song, true, seekMs, currentLines, player.duration.coerceAtLeast(0L))
            updateClusterMetadata(song, seekMs)
            handler.post {
                runCatching { LyricsOverlayService.start(applicationContext) }
                LyricsOverlayService.updateLyrics(applicationContext, PlaybackStateHolder.lyricState)
                runCatching { ClusterLyricService.start(applicationContext) }
            }
            loadMetadataAsync(song)
        }.onFailure {
            android.util.Log.e(TAG, "playSongAt failed", it)
            handleUnplayableSong(index)
        }
    }

    private suspend fun resolveStreamUrl(song: Song): String? {
        if (MediaPath.isOnline(song.path)) {
            // 6.1：原平台放不了会自动换源；登录失效 / 换了源都在这里提示一句
            val outcome = onlineMusicApi.resolvePlayUrlForSong(song)
            buildOnlineNotice(outcome)?.let { notice ->
                handler.post {
                    runCatching { Toast.makeText(applicationContext, notice, Toast.LENGTH_LONG).show() }
                }
            }
            return outcome.resolved?.url
        }
        MediaPath.parseRadioStreamUrl(song.path)?.let { return it }
        MediaPath.parsePodcastStreamUrl(song.path)?.let { return it }
        if (song.path.startsWith("http")) return song.path
        return null
    }

    /**
     * 把在线解析结果翻成给用户看的话：换源成功 / 登录失效。
     *
     * 登录失效只提示一次（重新登录时清除标记），不反复弹；
     * 平台名一律取注册表的本地化标签，不硬编码。
     */
    private fun buildOnlineNotice(outcome: OnlineMusicApi.OnlineResolveOutcome): String? {
        val messages = ArrayList<String>(2)
        val resolved = outcome.resolved
        val switchedFrom = resolved?.switchedFrom
        if (resolved != null && switchedFrom != null &&
            MusicSources.isKnown(switchedFrom) && MusicSources.isKnown(resolved.usedSource)
        ) {
            messages.add(
                getString(
                    R.string.source_switch_notice,
                    getString(MusicSources.labelRes(switchedFrom)),
                    getString(MusicSources.labelRes(resolved.usedSource)),
                )
            )
        }
        val expired = outcome.accountExpired
        if (expired != null && MusicSources.isKnown(expired) && !settings.wasAccountExpiryNoticeShown(expired)) {
            settings.markAccountExpiryNoticeShown(expired)
            messages.add(getString(R.string.account_expired_notice, getString(MusicSources.labelRes(expired))))
        }
        return messages.joinToString("\n").takeIf { it.isNotBlank() }
    }

    private fun handleUnplayableSong(index: Int) {
        PlaybackStateHolder.setResuming(false)
        if (settings.skipUnplayableVip && PlaybackStateHolder.activeLibrary == LibraryKind.ONLINE) {
            playNextSkipping(index)
        }
    }

    private fun handlePlaybackFailure() {
        PlaybackStateHolder.setResuming(false)
        // 只对在线库做「跳过不可播」；本地/ U 盘读错时不要随机跳下一首（会把上次记录顶掉）
        if (settings.skipUnplayableVip && PlaybackStateHolder.activeLibrary == LibraryKind.ONLINE) {
            playNext(auto = false, persist = false)
        }
    }

    private fun playNextSkipping(fromIndex: Int) {
        if (playlist.isEmpty()) return
        val next = (fromIndex + 1) % playlist.size
        if (next == fromIndex) return
        playSongAt(next, persist = false)
    }

    private fun songFileReadable(song: Song): Boolean {
        if (MediaPath.isStream(song.path)) return true
        if (song.path.startsWith("content://")) return true
        if (song.path.startsWith("http")) return true
        return runCatching { File(song.path).isFile }.getOrDefault(false)
    }

    private fun claimMediaControl() {
        acquireAudioFocus()
        ensureMediaSession()
        reassertMediaControl()
    }

    private fun reassertMediaControl() {
        ensureMediaSession()
        registerMediaButtonReceiver()
    }

    private fun registerMediaButtonReceiver() {
        runCatching {
            @Suppress("DEPRECATION")
            audioManager.registerMediaButtonEventReceiver(mediaButtonReceiver)
        }
    }

    private fun unregisterMediaButtonReceiver() {
        runCatching {
            @Suppress("DEPRECATION")
            audioManager.unregisterMediaButtonEventReceiver(mediaButtonReceiver)
        }
    }

    private fun ensureMediaSession() {
        if (mediaSession != null) return
        val player = exoPlayer ?: return
        runCatching {
            val wrapper = CarPlaylistPlayer(
                player = player,
                onSkipNext = { handler.post { playNext() } },
                onSkipPrevious = { handler.post { playPrevious() } },
                hasPlaylist = { playlist.isNotEmpty() }
            )
            sessionPlayer = wrapper
            mediaSession = MediaSession.Builder(this, wrapper)
                .setSessionActivity(
                    PendingIntent.getActivity(
                        this, 0, Intent(this, MainActivity::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
                .build()
        }.onFailure {
            android.util.Log.e(TAG, "MediaSession create failed", it)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        ensureMediaSession()
        return mediaSession
    }

    private fun releaseMediaSession() {
        runCatching { mediaSession?.release() }
        mediaSession = null
        sessionPlayer = null
    }

    private fun buildMediaItem(song: Song): MediaItem {
        val builder = MediaItem.Builder()
            .setUri(songUri(song))
            .setMediaId(song.path)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(song.title)
                    .setArtist(song.artist)
                    .build()
            )
        // Hint the container/MIME so ExoPlayer picks the right extractor even when the
        // source is a content:// document-tree URI with no file extension (custom folder
        // selection). Without this, m4a/flac/wav/ogg opened via SAF can fail to play.
        mapExtensionToMime(song.path)?.let { builder.setMimeType(it) }
        return builder.build()
    }

    private fun mapExtensionToMime(path: String): String? {
        return when (path.substringAfterLast('.', "").lowercase()) {
            "m4a", "mp4", "aac" -> MimeTypes.AUDIO_MP4
            "mp3" -> MimeTypes.AUDIO_MPEG
            "flac" -> MimeTypes.AUDIO_FLAC
            "wav", "wave" -> MimeTypes.AUDIO_WAV
            "ogg", "oga" -> MimeTypes.AUDIO_OGG
            else -> null
        }
    }

    private fun acquireAudioFocus() {
        if (hasAudioFocus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener, handler)
                .build()
            audioFocusRequest = request
            hasAudioFocus = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            hasAudioFocus = audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun releaseAudioFocus() {
        if (!hasAudioFocus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusListener)
        }
        hasAudioFocus = false
    }

    private fun loadLocalLyrics(song: Song): List<com.suisheng.player.model.LrcLine> {
        return metadataLoader.readLocalLyrics(song) ?: emptyList()
    }

    private fun persistSongLrcPath(songPath: String, lrcPath: String) {
        val idx = playlist.indexOfFirst { it.path == songPath }
        if (idx < 0) return
        val updated = playlist[idx].copy(lrcPath = lrcPath)
        playlist = playlist.toMutableList().apply { set(idx, updated) }
        PlaybackStateHolder.updateSongLrcPath(songPath, lrcPath)
        metadataScope.launch(Dispatchers.IO) {
            PlaylistCache.saveQueue(applicationContext, playlist)
        }
    }

    private fun loadMetadataAsync(song: Song) {
        metadataScope.launch {
            // 6.2：在线歌曲的「最近播放」在这里统一记账（无论从在线列表、队列还是自动下一首切到），
            // 去重前置、最多 100 条；本地歌曲不记（本地有自己的最近播放口径）。
            if (MediaPath.parseOnline(song.path) != null) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        OnlineLibraryStore(applicationContext).rememberRecentSong(song, onlineMusicApi)
                    }
                }
            }
            val cover = metadataLoader.loadCover(song)
            if (playlist.getOrNull(currentIndex)?.path == song.path && cover != null) {
                withContext(Dispatchers.Main) {
                    PlaybackStateHolder.setCoverArt(cover)
                }
            }

            val localDocument = metadataLoader.readLocalDocument(song)
            if (localDocument != null && localDocument.lines.isNotEmpty()) {
                // 本地已有歌词：直接发布，并把 store 里记的匹配模式（已选定 / 纯音乐）广播出去。
                if (playlist.getOrNull(currentIndex)?.path != song.path) return@launch
                song.lrcPath?.let { persistSongLrcPath(song.path, it) }
                currentLines = localDocument.lines
                val state = metadataLoader.matchState(song)
                withContext(Dispatchers.Main) {
                    publishLyrics(song, localDocument)
                    PlaybackStateHolder.setLyricMatchStatus(matchStatusOf(song, state))
                }
            } else {
                // 在线曲库自带的歌词接口是这首歌**自己的**词，仍排在联网搜索之前。
                // 6.0 换掉了 loadLyrics 那条「联网盲搜」链，这一步必须显式保留，
                // 否则在线曲库的歌会从「有词」退化成「去搜候选」。
                val apiLyrics = runCatching { metadataLoader.loadOnlineApiLyrics(song) }.getOrNull()
                if (apiLyrics != null) {
                    if (playlist.getOrNull(currentIndex)?.path != song.path) return@launch
                    apiLyrics.lrcPath?.let { persistSongLrcPath(song.path, it) }
                    currentLines = apiLyrics.lines
                    val state = metadataLoader.matchState(song)
                    withContext(Dispatchers.Main) {
                        publishLyrics(song, apiLyrics.document)
                        PlaybackStateHolder.setLyricMatchStatus(matchStatusOf(song, state))
                    }
                } else {
                    // 人工选过某一版（CONFIRMED）后不再自动覆盖：本地没词也不自动换回别的版本，
                    // 保留「已选定」状态，用户可到右上角「歌词与匹配」里手动换一版/重新匹配。
                    val matchState = metadataLoader.matchState(song)
                    if (matchState.mode == MatchMode.CONFIRMED) {
                        withContext(Dispatchers.Main) {
                            PlaybackStateHolder.setLyricMatchStatus(matchStatusOf(song, matchState))
                        }
                    } else {
                        applyAutoMatchResult(song, metadataLoader.autoMatch(song))
                    }
                }
            }

            // 落盘的旧歌词是 5.9.1 那批「有正文、没译文」的残缺数据时，先用旧的行把界面撑起来
            // （上面已经画完），再在后台补一次重取。不能让用户为了拿到译文去手动点「换渠道」，
            // 也不能让重取挡住首屏 —— 所以是「先显示、后刷新」，不是「先刷新」。
            if (localDocument != null && metadataLoader.isStaleLyrics(localDocument)) {
                val refreshed = runCatching { metadataLoader.loadLyrics(song, forceOnline = true) }
                    .getOrNull() ?: return@launch
                if (playlist.getOrNull(currentIndex)?.path != song.path) return@launch
                refreshed.lrcPath?.let { persistSongLrcPath(song.path, it) }
                currentLines = refreshed.lines
                withContext(Dispatchers.Main) {
                    publishLyrics(song, refreshed.document)
                }
            }
        }
    }

    /**
     * 把一份歌词文档发布到播放状态（唯一出口）。
     *
     * **顺序不可颠倒**：先写文档（行列表 + 文件内偏移），再灌本曲的用户偏移，最后才报进度 ——
     * `update()` 只换行列表、不清偏移，顺序反了偏移会在本帧被覆盖成 0。
     * 4 个调用点（本地词 / 在线接口词 / 自动采用 / 手动重载 / 用这一版）共用它，
     * 免得某一条链漏掉「写悬浮歌词」这一步。**只能在主线程调用。**
     */
    private fun publishLyrics(song: Song, document: LyricDocument) {
        val p = exoPlayer
        PlaybackStateHolder.setLyricDocument(document)
        PlaybackStateHolder.timebase.setUserOffset(perSongLyricPrefs.offsetMs(song))
        PlaybackStateHolder.update(
            song,
            p?.isPlaying == true,
            p?.currentPosition ?: 0L,
            document.lines,
            p?.duration?.coerceAtLeast(0L) ?: PlaybackStateHolder.durationMs,
        )
        LyricsOverlayService.updateLyrics(applicationContext, PlaybackStateHolder.lyricState)
    }

    /** 把 store 里的匹配记录翻成广播状态（本地已有词时用）。 */
    private fun matchStatusOf(song: Song, state: SongMatchState): LyricMatchStatus = when (state.mode) {
        MatchMode.INSTRUMENTAL -> LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.INSTRUMENTAL)
        MatchMode.CONFIRMED -> LyricMatchStatus(
            songPath = song.path,
            phase = LyricMatchPhase.CONFIRMED,
            currentProviderId = state.providerId,
            currentTitle = state.trackTitle,
        )
        MatchMode.AUTO -> LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.NONE)
    }

    /**
     * 自动流的统一收口：把 [AutoMatchResult] 映射成播放状态。
     *
     * 切歌首载与「取消匹配 / 撤销纯音乐后重跑」走的是同一套映射 —— 两处各写一遍
     * 必然有一处漏掉「待确认时不能动已有歌词」这条。
     *
     * 每个分支都先比对「这首歌还在播吗」：异步回来时用户可能已经切走了。
     */
    private suspend fun applyAutoMatchResult(song: Song, auto: AutoMatchResult) {
        if (playlist.getOrNull(currentIndex)?.path != song.path) return
        when (auto) {
            is AutoMatchResult.Adopted -> {
                auto.load.lrcPath?.let { persistSongLrcPath(song.path, it) }
                currentLines = auto.load.lines
                withContext(Dispatchers.Main) {
                    publishLyrics(song, auto.load.document)
                    PlaybackStateHolder.setLyricMatchStatus(
                        LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.NONE)
                    )
                }
            }
            is AutoMatchResult.NeedConfirm -> {
                // 一个字都不写：不动已有歌词 / 文档，只把候选交给面板
                matchCandidates = auto.candidates
                matchCandidatesSongPath = song.path
                val summaries = buildCandidateSummaries(song, auto.candidates)
                withContext(Dispatchers.Main) {
                    PlaybackStateHolder.setLyricMatchStatus(
                        LyricMatchStatus(
                            songPath = song.path,
                            phase = LyricMatchPhase.NEEDS_CONFIRM,
                            candidateCount = summaries.size,
                            candidates = summaries,
                        )
                    )
                }
            }
            AutoMatchResult.NoCandidate, AutoMatchResult.Backoff -> withContext(Dispatchers.Main) {
                PlaybackStateHolder.setLyricMatchStatus(
                    LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.NO_CANDIDATE)
                )
            }
            AutoMatchResult.Instrumental -> withContext(Dispatchers.Main) {
                PlaybackStateHolder.setLyricMatchStatus(
                    LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.INSTRUMENTAL)
                )
            }
            AutoMatchResult.OnlineDisabled -> withContext(Dispatchers.Main) {
                PlaybackStateHolder.setLyricMatchStatus(
                    LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.DISABLED)
                )
            }
        }
    }

    /** 候选摘要（面板行数据）。`hasTimeline` 一律从 null 起：先显示「正在确认…」，等探测结果。 */
    private fun buildCandidateSummaries(
        song: Song,
        candidates: List<LyricCandidate>,
    ): List<LyricCandidateSummary> {
        val query = MatchQuery(
            settings.lyricSearchTitle(song.path) ?: song.title,
            settings.lyricSearchArtist(song.path) ?: song.artist,
            song.durationMs,
        )
        return candidates.mapIndexed { index, c ->
            LyricCandidateSummary(
                index = index,
                providerId = c.providerId,
                title = c.title,
                artist = c.artist,
                durationSec = c.durationSec,
                hasCover = c.coverUrl != null,
                hasTimeline = null,
                recommended = SongMatchPolicy.isAutoPreferred(query, c.title),
            )
        }
    }

    // ------------------------------------------------------------ 歌曲匹配（6.0）

    /** 面板入口：现搜候选（忽略退避/纯音乐），结果替换候选集并广播。 */
    private fun searchAndPublishMatch() {
        val song = PlaybackStateHolder.currentSong ?: return
        matchJob?.cancel()
        matchJob = metadataScope.launch {
            withContext(Dispatchers.Main) {
                PlaybackStateHolder.setLyricMatchStatus(
                    LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.SEARCHING)
                )
            }
            val list = runCatching { metadataLoader.searchCandidatesFor(song) }.getOrNull().orEmpty()
            if (PlaybackStateHolder.currentSong?.path != song.path) return@launch
            val summaries = buildCandidateSummaries(song, list)
            matchCandidates = list
            matchCandidatesSongPath = song.path
            withContext(Dispatchers.Main) { publishCandidates(song, summaries) }
        }
    }

    /** 候选集广播（主线程）：空 = 没有找到；非空 = 待确认。 */
    private fun publishCandidates(song: Song, summaries: List<LyricCandidateSummary>) {
        val status = if (summaries.isEmpty()) {
            LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.NO_CANDIDATE)
        } else {
            LyricMatchStatus(
                songPath = song.path,
                phase = LyricMatchPhase.NEEDS_CONFIRM,
                candidateCount = summaries.size,
                candidates = summaries,
            )
        }
        PlaybackStateHolder.setLyricMatchStatus(status)
    }

    /**
     * 面板打开时补齐 `hasTimeline`（每个候选最多一次真实请求，结果被取词闭包的 memo 复用，
     * 用户点「用这一版」时不会再发一次）。
     *
     * `Failed`（网络不通）不写结论，行内保持「正在确认…」—— 猜成「无歌词」会把一次断网
     * 说成「这一版没有歌词」，用户就再也不会去点它了。
     */
    private fun probeMatch() {
        val song = PlaybackStateHolder.currentSong ?: return
        if (matchCandidatesSongPath != song.path || matchCandidates.isEmpty()) return
        if (PlaybackStateHolder.lyricMatchStatus.probing) return
        val targets = matchCandidates
        matchJob?.cancel()
        matchJob = metadataScope.launch {
            withContext(Dispatchers.Main) { setProbing(song, true) }
            try {
                // 直接把取词结果本身带回主线程：它已经区分了「有词（带不带时间轴）」/
                // 「这一版没有词」/「这次没取成（断网）」，再压成一个 Boolean 就把后两者混了。
                val probes = targets.map { c -> runCatching { c.fetch() }.getOrNull() }
                if (PlaybackStateHolder.currentSong?.path != song.path) return@launch
                withContext(Dispatchers.Main) { mergeTimelines(song, probes) }
            } finally {
                // 协程被取消（切歌 / 又开了一次搜索）时也要把「正在确认」复位，
                // 否则面板会永久停在探测态、再点也发不出新的探测。
                handler.post {
                    if (PlaybackStateHolder.lyricMatchStatus.probing) setProbing(song, false)
                }
            }
        }
    }

    /** 只改 `probing` 一位（主线程）。 */
    private fun setProbing(song: Song, probing: Boolean) {
        val current = PlaybackStateHolder.lyricMatchStatus
        if (current.songPath != song.path) return
        PlaybackStateHolder.setLyricMatchStatus(current.copy(probing = probing))
    }

    /** 把探测结果并回候选摘要（主线程）。已探测过的行不再被覆盖。 */
    private fun mergeTimelines(song: Song, probes: List<CandidateFetch?>) {
        val current = PlaybackStateHolder.lyricMatchStatus
        if (current.songPath != song.path) return
        val merged = current.candidates.map { summary ->
            if (summary.hasTimeline != null) {
                summary
            } else {
                when (val probe = probes.getOrNull(summary.index)) {
                    is CandidateFetch.Doc -> summary.copy(hasLyric = true, hasTimeline = probe.timed)
                    CandidateFetch.NoLyric -> summary.copy(hasLyric = false, hasTimeline = false)
                    // 断网：不写结论，行内保持「正在确认…」，等下一次探测
                    CandidateFetch.Failed, null -> summary
                }
            }
        }
        PlaybackStateHolder.setLyricMatchStatus(current.copy(candidates = merged, probing = false))
    }

    /**
     * 「用这一版」。
     *
     * 每条分支都必须走到 [PlaybackStateHolder.notifyLyricMatchResult]：播放页靠它解除
     * 「正在换…」的忙碌态，漏一条就会让面板永久卡住。
     */
    private fun applyMatch(intent: Intent) {
        val song = PlaybackStateHolder.currentSong
        if (song == null) {
            postMain { notifyMatchResult(LyricApplyOutcome.NO_SONG) }
            return
        }
        val index = intent.getIntExtra(EXTRA_CANDIDATE_INDEX, -1)
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path != null && path != song.path) {
            postMain { notifyMatchResult(LyricApplyOutcome.CANCELLED, index) }
            return
        }
        val candidate = matchCandidates.takeIf { matchCandidatesSongPath == song.path }?.getOrNull(index)
        if (candidate == null) {
            // 候选集已被切歌清掉 / 又搜过一次：让面板自己去重画
            postMain { notifyMatchResult(LyricApplyOutcome.NO_CANDIDATE, index) }
            return
        }
        if (!matchApplyInFlight.compareAndSet(false, true)) {
            postMain { notifyMatchResult(LyricApplyOutcome.BUSY, index, candidate) }
            return
        }
        metadataScope.launch {
            try {
                val state = metadataLoader.matchState(song)
                if (state.mode == MatchMode.CONFIRMED && state.providerId == candidate.providerId &&
                    state.trackTitle == candidate.title
                ) {
                    postMain { notifyMatchResult(LyricApplyOutcome.UNCHANGED, index, candidate) }
                    return@launch
                }
                val result = metadataLoader.applyMatchedLyric(song, candidate)
                val stillCurrent = PlaybackStateHolder.currentSong?.path == song.path
                if (result.outcome == LyricApplyOutcome.APPLIED && stillCurrent) {
                    if (result.coverReplaced && result.coverPath != null) {
                        val coverPath = result.coverPath
                        withContext(Dispatchers.Main) { PlaybackStateHolder.setCoverArt(coverPath) }
                        // 专辑墙用专辑名做键、自己缓存位图，不通知就永远是旧图
                        PlaybackStateHolder.invokeCoverCacheInvalidators(song)
                    }
                    result.lrcPath?.let { persistSongLrcPath(song.path, it) }
                    val document = result.document
                    if (document != null) {
                        currentLines = document.lines
                        withContext(Dispatchers.Main) {
                            publishLyrics(song, document)
                            PlaybackStateHolder.setLyricMatchStatus(confirmedStatus(song, candidate))
                        }
                    }
                    postMain {
                        notifyMatchResult(LyricApplyOutcome.APPLIED, index, candidate, result.coverReplaced)
                    }
                } else if (result.outcome == LyricApplyOutcome.APPLIED) {
                    // 下载期间切了歌：`.lrcx` 已经落在那一首自己名下、store 也记好了，
                    // 但界面已经是另一首歌的 —— 只回 CANCELLED，不去改当前广播状态
                    // （改了会把新歌刚广播的「待确认 / 无候选」冲掉）。
                    postMain { notifyMatchResult(LyricApplyOutcome.CANCELLED, index, candidate) }
                } else {
                    postMain { notifyMatchResult(result.outcome, index, candidate, false) }
                }
            } catch (_: Exception) {
                postMain { notifyMatchResult(LyricApplyOutcome.IO_FAILED, index, candidate) }
            } finally {
                matchApplyInFlight.set(false)
            }
        }
    }

    /** 应用成功后的状态（主线程）：保留候选行，只把「当前歌词」指向新选中的那一版。 */
    private fun confirmedStatus(song: Song, candidate: LyricCandidate): LyricMatchStatus {
        val current = PlaybackStateHolder.lyricMatchStatus
        val rows = if (current.songPath == song.path) current.candidates else emptyList()
        return LyricMatchStatus(
            songPath = song.path,
            phase = LyricMatchPhase.CONFIRMED,
            candidateCount = rows.size,
            candidates = rows,
            currentProviderId = candidate.providerId,
            currentTitle = candidate.title,
        )
    }

    /** 标记 / 撤销「这是纯音乐」。撤销后立刻回到自动挑（用户的意思就是「现在再找一次」）。 */
    private fun setInstrumental(on: Boolean) {
        val song = PlaybackStateHolder.currentSong ?: return
        metadataScope.launch {
            metadataLoader.setInstrumental(song, on)
            if (PlaybackStateHolder.currentSong?.path != song.path) return@launch
            withContext(Dispatchers.Main) {
                if (on) {
                    matchCandidates = emptyList()
                    matchCandidatesSongPath = null
                }
                PlaybackStateHolder.setLyricMatchStatus(
                    LyricMatchStatus(
                        songPath = song.path,
                        phase = if (on) LyricMatchPhase.INSTRUMENTAL else LyricMatchPhase.NONE,
                    )
                )
            }
            if (!on) runAutoMatch(song)
        }
    }

    /** 「取消匹配，回到自动挑」：清记录后立刻重跑自动流（不删已落盘的歌词文件）。 */
    private fun clearMatch() {
        val song = PlaybackStateHolder.currentSong ?: return
        metadataScope.launch {
            metadataLoader.clearMatch(song)
            runAutoMatch(song)
        }
    }

    /** 重跑自动流（面板「取消匹配 / 撤销纯音乐」之后）。 */
    private fun runAutoMatch(song: Song) {
        matchJob?.cancel()
        matchJob = metadataScope.launch {
            withContext(Dispatchers.Main) {
                PlaybackStateHolder.setLyricMatchStatus(
                    LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.SEARCHING)
                )
            }
            val auto = runCatching { metadataLoader.autoMatch(song) }.getOrNull() ?: return@launch
            applyAutoMatchResult(song, auto)
        }
    }

    /** 从 IO 协程回主线程（`setLyricMatchStatus` / `notifyLyricMatchResult` 只能在主线程）。 */
    private fun postMain(block: () -> Unit) {
        handler.post {
            runCatching(block).onFailure { android.util.Log.e(TAG, "postMain failed", it) }
        }
    }

    /** 回报一次「用这一版」的结果。**只能在主线程调用。** */
    private fun notifyMatchResult(
        outcome: LyricApplyOutcome,
        index: Int = -1,
        candidate: LyricCandidate? = null,
        coverReplaced: Boolean = false,
    ) {
        PlaybackStateHolder.notifyLyricMatchResult(
            LyricMatchResult(
                outcome = outcome,
                candidateIndex = index,
                title = candidate?.title,
                providerId = candidate?.providerId,
                coverReplaced = coverReplaced,
            )
        )
    }

    private fun songUri(song: Song): Uri {
        return when {
            song.path.startsWith("http") -> Uri.parse(song.path)
            MediaPath.isOnline(song.path) -> Uri.parse("about:blank")
            MediaPath.isRadio(song.path) -> Uri.parse(MediaPath.parseRadioStreamUrl(song.path).orEmpty())
            MediaPath.isPodcast(song.path) -> Uri.parse(MediaPath.parsePodcastStreamUrl(song.path).orEmpty())
            song.path.startsWith("content://") -> Uri.parse(song.path)
            else -> Uri.fromFile(File(song.path))
        }
    }

    private fun togglePlayPause() {
        val p = exoPlayer ?: return
        setPlaybackState(shouldPlay = p.mediaItemCount <= 0 || !p.isPlaying)
    }

    private fun setPlaybackState(shouldPlay: Boolean) {
        runCatching {
            val p = exoPlayer ?: return@runCatching
            if (p.mediaItemCount <= 0) {
                if (shouldPlay && playlist.isNotEmpty()) {
                    playSongAt(currentIndex.coerceIn(0, playlist.lastIndex))
                }
                return@runCatching
            }
            if (shouldPlay) {
                persistCurrent = true
                PlaybackStateHolder.setUserPaused(false)
                PlaybackStateHolder.setResuming(false)
                p.play()
            } else {
                PlaybackStateHolder.setUserPaused(true)
                PlaybackStateHolder.setResuming(false)
                p.pause()
            }
            val song = playlist.getOrNull(currentIndex)
            updateNotification(song)
            PlaybackStateHolder.update(song, p.isPlaying, p.currentPosition, currentLines, p.duration.coerceAtLeast(0L))
            persistProgress(song, p.currentPosition)
        }.onFailure {
            android.util.Log.e(TAG, "setPlaybackState failed", it)
        }
    }

    /**
     * @param auto true 表示「播完自动续播」。单曲循环只在自动续播时重播当前曲；
     * 手动下一曲、跳过不可播曲目仍强制切下一首，避免死循环。
     */
    private fun playNext(auto: Boolean = false, persist: Boolean = true) {
        runCatching {
            if (playlist.isEmpty()) return@runCatching
            if (auto && PlaybackStateHolder.playMode == PlaybackMode.REPEAT_ONE) {
                playSongAt(currentIndex, persist = persist)
                return@runCatching
            }
            val next = when (PlaybackStateHolder.playMode) {
                PlaybackMode.SHUFFLE -> {
                    if (shuffleQueue.isEmpty()) refillShuffleQueue()
                    shuffleQueue.removeFirstOrNull() ?: Random.nextInt(playlist.size)
                }
                PlaybackMode.REPEAT_ONE, PlaybackMode.ORDER ->
                    if (currentIndex + 1 < playlist.size) currentIndex + 1 else 0
            }
            playSongAt(next, persist = persist)
        }.onFailure {
            android.util.Log.e(TAG, "playNext failed", it)
        }
    }

    private fun playPrevious() {
        runCatching {
            if (playlist.isEmpty()) return@runCatching
            val p = exoPlayer ?: return@runCatching
            if (p.mediaItemCount > 0 && p.currentPosition > 3000) {
                p.seekTo(0)
                return@runCatching
            }
            val prev = when (PlaybackStateHolder.playMode) {
                PlaybackMode.SHUFFLE -> {
                    if (shuffleQueue.isEmpty()) refillShuffleQueue()
                    shuffleQueue.removeLastOrNull() ?: Random.nextInt(playlist.size)
                }
                PlaybackMode.REPEAT_ONE, PlaybackMode.ORDER ->
                    if (currentIndex - 1 >= 0) currentIndex - 1 else playlist.lastIndex
            }
            playSongAt(prev)
        }.onFailure {
            android.util.Log.e(TAG, "playPrevious failed", it)
        }
    }

    private fun refillShuffleQueue() {
        shuffleQueue = playlist.indices.filter { it != currentIndex }.shuffled().toMutableList()
    }

    // ------------------------------------------------------------ 队列增删（期 4）

    /**
     * 从播放队列移除第 [index] 首。
     *
     * `currentIndex` 的调整规则（与 [com.suisheng.player.ui.QueuePanel] 本地快照严格一致）：
     * - `index < currentIndex` → `currentIndex--`，当前这首不被打断；
     * - `index > currentIndex` → 不变；
     * - `index == currentIndex` → 接着播「原来的下一首」：`playlist` 已经缩短，
     *   `index` 天然就指向它；删的是最后一项时回退到新的末位（不越界、也不会随机跳）；
     * - 删空 → 停播并把队列置空。
     */
    private fun removeFromQueue(index: Int) {
        if (index !in playlist.indices) return

        val removedCurrent = index == currentIndex
        playlist = playlist.toMutableList().apply { removeAt(index) }

        if (playlist.isEmpty()) {
            currentIndex = -1
            runCatching { exoPlayer?.pause() }
            runCatching { exoPlayer?.stop() }
            // 播放器里还挂着刚被移出的那一首，不清掉的话通知/媒体会话会继续显示它
            runCatching { exoPlayer?.clearMediaItems() }
            refillShuffleQueue()
            PlaybackStateHolder.notifyQueueChanged(emptyList(), -1)
            // saveQueue 对空列表直接 return（不会覆盖旧文件），所以这里改走删除
            clearPersistedQueue()
            updateNotification(null)
            return
        }

        if (removedCurrent) {
            val target = index.coerceAtMost(playlist.lastIndex)
            currentIndex = target
            refillShuffleQueue()
            // 先同步队列再起播：playSongAt 内部会按 PlaybackStateHolder.songs 反查索引，
            // 列表还是旧的话它会算出错的下标
            PlaybackStateHolder.notifyQueueChanged(playlist, currentIndex)
            playSongAt(target)
            persistQueue()
            return
        }

        if (index < currentIndex) currentIndex -= 1
        refillShuffleQueue()
        PlaybackStateHolder.notifyQueueChanged(playlist, currentIndex)
        persistQueue()
    }

    /** 批量追加到队列尾：不打断播放，已在队列里的 path 跳过。 */
    private fun addToQueue(songs: List<Song>) {
        if (songs.isEmpty()) return
        val existing = playlist.map { it.path }.toHashSet()
        val fresh = songs.filterNot { it.path in existing }
        if (fresh.isEmpty()) return
        playlist = playlist + fresh
        refillShuffleQueue()
        PlaybackStateHolder.notifyQueueChanged(playlist, currentIndex)
        persistQueue()
    }

    /**
     * 把一首歌插回队列的指定位置（[ACTION_QUEUE_INSERT]）。
     *
     * 存在的意义只有一个：**撤销上一次删除**。所以它刻意不触发任何播放动作——
     * 用户刚删了一首又反悔，撤销应该恢复「队列原样」，而不是顺手把播放跳走。
     *
     * [index] 用的是删除前的位置快照，队列在删与插之间可能又被别的操作改过
     * （队列清空、又追加了新歌），所以先 `coerceIn` 夹到合法区间，插到末尾也不会崩。
     *
     * 当前项下标修正：插入点若不晚于当前项（`at <= currentIndex`），原来的当前项在列表里
     * 整体后移了一位，`currentIndex` 必须同步 +1，否则播放页 / 通知会显示成隔壁那首歌。
     */
    private fun insertIntoQueue(index: Int, song: Song?) {
        if (song == null) return
        // 已经在队列里就不重复插：撤销是一次性的，重复插入会把队列撑出一份副本
        if (playlist.any { it.path == song.path }) return
        val at = index.coerceIn(0, playlist.size)
        playlist = playlist.toMutableList().apply { add(at, song) }
        if (currentIndex < 0) {
            // 「把队列删空之后再撤销」这一条：此刻没有当前项，插回来就该让它成为当前项，
            // 否则队列里有一首歌却没有任何 ♪，点播放也没有确定的目标。
            currentIndex = at
        } else if (at <= currentIndex) {
            currentIndex += 1
        }
        refillShuffleQueue()
        PlaybackStateHolder.notifyQueueChanged(playlist, currentIndex)
        persistQueue()
    }

    /** 批量移出队列：只从播放队列移除，绝不删文件。 */
    private fun removePathsFromQueue(paths: Set<String>) {
        if (paths.isEmpty() || playlist.isEmpty()) return
        val currentPath = playlist.getOrNull(currentIndex)?.path
        val kept = playlist.filterNot { it.path in paths }
        if (kept.isEmpty()) {
            clearQueue()
            return
        }
        val currentRemoved = currentPath != null && paths.contains(currentPath)
        currentIndex = kept.indexOfFirst { it.path == currentPath }.takeIf { it >= 0 } ?: 0
        playlist = kept
        refillShuffleQueue()
        // 先同步队列再起播：playSongAt 会按 PlaybackStateHolder.songs 反查索引
        PlaybackStateHolder.notifyQueueChanged(playlist, currentIndex)
        if (currentRemoved) playSongAt(currentIndex)
        persistQueue()
    }

    /** 清空整个播放队列并停播。 */
    private fun clearQueue() {
        playlist = emptyList()
        currentIndex = -1
        runCatching { exoPlayer?.stop() }
        // 队列空了就别再让播放器挂着一个 mediaItem（通知 / 车机会继续显示那一首）
        runCatching { exoPlayer?.clearMediaItems() }
        refillShuffleQueue()
        PlaybackStateHolder.setQueue(emptyList(), -1)
        clearPersistedQueue()
        updateNotification(null)
    }

    // ------------------------------------------------------------ 音效（期 5）

    /**
     * 把 [EqSettings] 的当前值施加到系统音效上。
     *
     * 三点约定：
     * - `audioSessionId == 0`（这台设备分配不出会话）→ 直接返回，什么都不做；
     * - 控制器**懒创建**：第一次收到 [ACTION_APPLY_EQ] 才 `new AudioEffectController(...)`，
     *   之后复用同一个（每次都重建 `Equalizer` 会闪断声音）；
     * - 控制器内部所有系统调用都已经 `runCatching` 兜住，设备不支持只是降级，不会崩。
     */
    private fun applyEqualizer() {
        if (audioSessionId == 0) return
        val controller = audioEffects ?: AudioEffectController(audioSessionId).also { audioEffects = it }
        controller.apply(EqSettings(this))
    }

    /** 队列变动后落盘（与 `persistSongLrcPath` 同一条链路，只是多带了当前媒体库）。 */
    private fun persistQueue() {
        val snapshot = playlist
        if (snapshot.isEmpty()) return
        val library = PlaybackStateHolder.activeLibrary
        metadataScope.launch(Dispatchers.IO) {
            PlaylistCache.saveQueue(applicationContext, snapshot, library)
        }
    }

    /**
     * 删除落盘队列。
     *
     * `PlaylistCache` 没有「清空」接口，而且 `saveQueue()` 遇到空列表会直接 return，
     * 所以清空队列时只能按它使用的文件名把文件删掉；文件名与 `data/PlaylistCache.kt`
     * 里的常量一一对应，那边改了这里要跟着改。
     */
    private fun clearPersistedQueue() {
        metadataScope.launch(Dispatchers.IO) {
            PERSISTED_QUEUE_FILES.forEach { name ->
                runCatching { File(filesDir, name).delete() }
            }
        }
    }

    private fun reloadLyrics(intent: Intent) {
        val song = playlist.getOrNull(currentIndex) ?: return
        val title = intent.getStringExtra(EXTRA_SEARCH_TITLE)?.trim().orEmpty()
        val artist = intent.getStringExtra(EXTRA_SEARCH_ARTIST)?.trim().orEmpty()
        if (title.isNotEmpty()) {
            settings.setLyricSearchOverride(song.path, title, artist.ifBlank { song.artist })
        }
        metadataScope.launch {
            val result = metadataLoader.loadLyrics(song, forceOnline = true) ?: return@launch
            if (playlist.getOrNull(currentIndex)?.path != song.path) return@launch
            // 手动重搜 = 用户自己重新挑过一次：旧的「人工匹配」记录不再成立，
            // 否则下次切回来还会显示上一版的名字，而屏幕上已经是新搜到的词。
            metadataLoader.clearMatch(song)
            result.lrcPath?.let { persistSongLrcPath(song.path, it) }
            currentLines = result.lines
            withContext(Dispatchers.Main) {
                publishLyrics(song, result.document)
                PlaybackStateHolder.setLyricMatchStatus(
                    LyricMatchStatus(songPath = song.path, phase = LyricMatchPhase.NONE)
                )
            }
        }
    }

    /**
     * 重新加载当前曲目的封面。
     *
     * `SongMetadataLoader.loadCover()` 只要缓存文件存在且非空就直接返回，所以必须走
     * `SongMetadataLoader.reloadCover()` 强制重解析；它会在**同一路径**上原子替换内容，
     * 成功后复用 [PlaybackStateHolder.setCoverArt] 广播一次，黑胶中心 / 信息页 / 迷你条
     * 就会重新解码，三处视图层一行都不用改。
     *
     * 失败时**绝不调用** `setCoverArt`（包括传 null）：原图、播放与黑胶旋转相位全部保持原样。
     * 结果是一次性事件，带着具体原因交给播放页 —— 5.9.1 只回一个 Boolean，
     * 「在线封面关着」「文件没内嵌也没搜到」全被压成同一句「未能重新加载封面」。
     */
    private fun reloadCover() {
        val song = PlaybackStateHolder.currentSong ?: playlist.getOrNull(currentIndex)
        if (song == null) {
            PlaybackStateHolder.notifyCoverReloadResult(CoverReloadResult(CoverReloadOutcome.NO_SONG))
            return
        }
        // 与 UI 的 LOADING 状态、菜单项禁用构成第三道闸：同一缓存文件绝不并发写。
        // 抢不到也要回报，否则 UI 只能干等 30s 超时。
        if (!coverReloadInFlight.compareAndSet(false, true)) {
            PlaybackStateHolder.notifyCoverReloadResult(CoverReloadResult(CoverReloadOutcome.BUSY))
            return
        }

        metadataScope.launch {
            try {
                val result = try {
                    val reloaded = metadataLoader.reloadCover(song)
                    // 加载期间切歌：丢弃结果，不把 A 的封面刷到 B 上
                    if (reloaded.outcome == CoverReloadOutcome.UPDATED &&
                        PlaybackStateHolder.currentSong?.path != song.path
                    ) {
                        CoverReloadResult(CoverReloadOutcome.CANCELLED)
                    } else {
                        // 只有真换了图才广播：UNCHANGED 时图一个字节都没变，
                        // 广播只会让三个显示端白解码一次同一张图。
                        if (reloaded.outcome == CoverReloadOutcome.UPDATED) {
                            reloaded.path?.let { path ->
                                withContext(Dispatchers.Main) {
                                    PlaybackStateHolder.setCoverArt(path)
                                }
                            }
                            PlaybackStateHolder.invokeCoverCacheInvalidators(song)
                        }
                        reloaded
                    }
                } catch (_: Exception) {
                    CoverReloadResult(CoverReloadOutcome.IO_FAILED)
                }
                withContext(Dispatchers.Main) {
                    PlaybackStateHolder.notifyCoverReloadResult(result)
                }
            } finally {
                coverReloadInFlight.set(false)
            }
        }
    }

    private fun updateClusterMetadata(song: Song?, positionMs: Long) {
        if (song == null) return
        if (!settings.clusterLyricsEnabled) return
        val lyricLine = LrcParser.findState(currentLines, positionMs).currentLine?.text
        val subtitle = lyricLine?.takeIf { it.isNotBlank() } ?: song.artist
        val key = "${song.path}|$subtitle"
        if (key == lastClusterMetadataKey) return
        lastClusterMetadataKey = key
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setAlbumTitle(song.artist)
            .setDisplayTitle(song.title)
            .setSubtitle(subtitle)
            .setDescription(lyricLine ?: song.title)
            .build()
        val player = exoPlayer ?: return
        if (player.mediaItemCount <= 0) return
        val current = player.currentMediaItem ?: return
        runCatching {
            player.replaceMediaItem(
                player.currentMediaItemIndex.coerceAtLeast(0),
                current.buildUpon().setMediaMetadata(metadata).build()
            )
        }
        updateNotification(song, subtitle)
    }

    private fun persistProgress(song: Song?, positionMs: Long) {
        if (song == null) return
        if (!persistCurrent) return
        val library = PlaybackStateHolder.activeLibrary
        settings.setLastSong(library, song.path, positionMs)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 从最近任务划掉前再存一次当前进度，减少「刚听一半就被清掉」的丢失
        runCatching {
            val song = playlist.getOrNull(currentIndex)
            if (song != null) persistProgress(song, exoPlayer?.currentPosition ?: 0L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runCatching {
            val song = playlist.getOrNull(currentIndex)
            if (song != null) persistProgress(song, exoPlayer?.currentPosition ?: 0L)
        }
        PlaybackStateHolder.setResuming(false)
        handler.removeCallbacks(progressRunnable)
        releaseAudioFocus()
        unregisterMediaButtonReceiver()
        releaseMediaSession()
        // 音效句柄必须比播放器先放：Equalizer 挂在 session 上，播放器先死会让它变成僵尸句柄
        audioEffects?.release()
        audioEffects = null
        runCatching { exoPlayer?.release() }
        exoPlayer = null
        foregroundStarted = false
        mediaControlRecovery.reset()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun readPlaylist(intent: Intent): ArrayList<SongParcelable>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(EXTRA_PLAYLIST, SongParcelable::class.java)
        } else {
            intent.getParcelableArrayListExtra(EXTRA_PLAYLIST)
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_playback), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(song: Song?, subtitle: String? = null): Notification {
        val title = song?.title ?: getString(R.string.app_name)
        val line = subtitle?.takeIf { it.isNotBlank() }
        val text = line ?: song?.artist?.takeIf { it.isNotBlank() } ?: getString(R.string.now_playing)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_play)
            .setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        mediaSession?.let { session ->
            runCatching { builder.setStyle(MediaStyleNotificationHelper.MediaStyle(session)) }
        }
        return builder.build()
    }

    private fun updateNotification(song: Song?, subtitle: String? = null) {
        if (!foregroundStarted) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(song, subtitle))
        }
    }

    companion object {
        const val ACTION_PLAY_INDEX = "play_index"
        const val ACTION_TOGGLE = "toggle"
        const val ACTION_PLAY = "play"
        const val ACTION_PAUSE = "pause"
        const val ACTION_NEXT = "next"
        const val ACTION_PREV = "prev"
        const val ACTION_SET_MODE = "set_mode"
        const val ACTION_SET_SPEED = "set_speed"
        const val ACTION_RESUME = "resume"
        const val ACTION_SEEK = "seek"
        /**
         * 「点某一句歌词」：`EXTRA_SEEK` + `EXTRA_PATH`，seek 之后**保证起播**
         * （暂停态点歌词行也要开始唱这一句）。要抢焦点/会话，所以进 [MEDIA_CONTROL_ACTIONS]。
         */
        const val ACTION_SEEK_AND_PLAY = "seek_and_play"
        /** 面板现搜候选：忽略 24h 退避与纯音乐标记，不落盘。 */
        const val ACTION_MATCH_SEARCH = "match_search"
        /** 为当前候选补齐「有没有歌词 / 有没有时间轴」。 */
        const val ACTION_MATCH_PROBE = "match_probe"
        /** 「用这一版」：`EXTRA_CANDIDATE_INDEX` + `EXTRA_PATH`。 */
        const val ACTION_MATCH_APPLY = "match_apply"
        /** 标记 / 撤销纯音乐：`EXTRA_VALUE` = 1 标记 / 0 撤销。 */
        const val ACTION_MATCH_INSTRUMENTAL = "match_instrumental"
        /** 取消人工匹配，回到自动挑。 */
        const val ACTION_MATCH_CLEAR = "match_clear"
        const val ACTION_RELOAD_LYRICS = "reload_lyrics"
        /** 重新加载当前曲目封面：无参数，绕过缓存快路重解析一次；纯元数据动作，不拉前台。 */
        const val ACTION_RELOAD_COVER = "reload_cover"
        /** 队列跳转：`EXTRA_INDEX` = 目标下标（越界忽略）。 */
        const val ACTION_QUEUE_JUMP = "queue_jump"
        /** 队列移除：`EXTRA_INDEX` = 要移出的下标（越界忽略）。 */
        const val ACTION_QUEUE_REMOVE = "queue_remove"
        /** 队列清空：无参数，清空列表 + 停播 + 删除落盘队列。 */
        const val ACTION_QUEUE_CLEAR = "queue_clear"
        /** 批量加入队列尾：`EXTRA_PLAYLIST` = `ArrayList<SongParcelable>`，不打断播放。 */
        const val ACTION_QUEUE_ADD = "queue_add"
        /** 批量移出队列：`EXTRA_PATHS` = `ArrayList<String>`，只移队列不删文件。 */
        const val ACTION_QUEUE_REMOVE_PATHS = "queue_remove_paths"
        /**
         * 撤销删除：`EXTRA_INDEX` = 原来所在的位置，`EXTRA_PLAYLIST` = 单首 `SongParcelable`。
         * 只把歌插回队列原位，**不起播**。
         */
        const val ACTION_QUEUE_INSERT = "queue_insert"
        /** 音效（均衡器）设置变更：无参数，服务读 `EqSettings` 后重新施加到系统音效。不拉前台。 */
        const val ACTION_APPLY_EQ = "apply_eq"
        const val ACTION_STOP = "stop"
        /**
         * 冷启动预热：只恢复落盘队列 + 建媒体会话，不播放、不建前台通知。
         * 由 `SuishengApp.onCreate()` 发出，让 App 首帧就有可播的内容与可控制的会话。
         */
        const val ACTION_ENSURE_SESSION = "ensure_session"
        const val EXTRA_INDEX = "index"
        const val EXTRA_SEEK = "seek"
        const val EXTRA_LIBRARY = "library"
        const val EXTRA_PLAYLIST = "playlist"
        const val EXTRA_PATHS = "paths"
        const val EXTRA_MODE = "mode"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_SEARCH_TITLE = "search_title"
        const val EXTRA_SEARCH_ARTIST = "search_artist"
        const val EXTRA_CANDIDATE_INDEX = "candidate_index"
        const val EXTRA_PATH = "song_path"
        const val EXTRA_VALUE = "value"
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "MusicPlaybackService"
        private val MEDIA_CONTROL_ACTIONS = setOf(
            ACTION_PLAY_INDEX, ACTION_TOGGLE, ACTION_PLAY, ACTION_PAUSE,
            ACTION_NEXT, ACTION_PREV, ACTION_RESUME, ACTION_SEEK_AND_PLAY
        )

        /** `data/PlaylistCache.kt` 里的队列文件名，清空队列时按名删除（那边没有 clear 接口）。 */
        private val PERSISTED_QUEUE_FILES = listOf(
            "play_queue.json",
            "play_queue_music.json",
            "play_queue_online.json",
            "play_queue_radio.json",
            "play_queue_podcast.json",
        )
    }
}

/**
 * 在 [songs] 中定位要播放的曲目（6.3.2）。
 *
 * 优先按路径匹配：发起方的 index 只对发起方手里的那份列表有效，服务实际采用的队列
 * 可能是另一份快照（顺序、是否过滤隐藏目录、是否子集都可能不同）；只有没带路径时
 * 才退回调用方给的 [fallbackIndex]。
 */
internal fun resolvePlayIndex(songs: List<Song>, targetPath: String?, fallbackIndex: Int): Int {
    if (targetPath != null) {
        val byPath = songs.indexOfFirst { it.path == targetPath }
        if (byPath >= 0) return byPath
    }
    if (songs.isEmpty()) return 0
    return fallbackIndex.coerceIn(0, songs.lastIndex)
}

/**
 * 从候选队列里挑出实际要用的那一份（6.3.2）。
 *
 * 带 [wantedPath] 时优先选包含该曲目的列表；都不包含（或没带路径）时退回第一个非空候选，
 * 与旧行为一致。
 */
internal fun pickPlaylistForPath(candidates: List<List<Song>>, wantedPath: String?): List<Song>? {
    if (wantedPath != null) {
        candidates.firstOrNull { list -> list.any { it.path == wantedPath } }?.let { return it }
    }
    return candidates.firstOrNull()
}

package com.suisheng.player.data

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.suisheng.player.MusicPlaybackService
import com.suisheng.player.model.LibraryKind
import com.suisheng.player.model.Song
import com.suisheng.player.playback.PlaybackStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object PlaybackBootstrap {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 一次曲库扫描的结果；[complete] 为 false 时 [songs] 只是残缺快照，不能落盘覆盖旧缓存。 */
    data class MusicScanResult(
        val songs: List<Song>,
        val complete: Boolean,
    )

    /**
     * 扫描曲库。
     *
     * 只有「所有配置的扫描根都已挂载」且结果非空时才写缓存（6.3.1）：U 盘开机后晚挂载时
     * 扫出来的空表 / 残表不能覆盖掉上一次的完整缓存，否则下次连上次那首都找不到。
     */
    fun scanMusicLibrary(context: Context, settings: SettingsRepository): MusicScanResult {
        val result = MusicScanner(
            context,
            settings.scanPaths(),
            settings.scanTreeUris()
        ).scanDetailed()
        if (result.complete && result.songs.isNotEmpty()) {
            PlaylistCache.save(context, result.songs)
        }
        return MusicScanResult(result.songs, result.complete)
    }

    fun loadCachedMusic(context: Context): List<Song> = PlaylistCache.load(context)

    /**
     * 上次播放曲目在 [songs] 中可恢复的下标；返回 null 表示这次还不能恢复
     * （没有记录 / 列表里暂时没有 / 存储卷还没就绪）。
     *
     * **不会因为「暂时找不到」清空记录**（6.3.1）：开机时 U 盘还没挂载、MediaStore 还没索引
     * 都可能临时找不到，旧实现直接 `setLastSong(null, 0)` 会把记住的曲目和秒数一起抹掉。
     * 失效记录只由用户后续操作（播放新歌、队列移除等）自然覆盖。
     */
    fun resumeIndexFor(
        songs: List<Song>,
        settings: SettingsRepository,
        library: LibraryKind = settings.lastActiveLibrary,
        readiness: StorageReadiness = StorageReadiness(),
    ): Int? {
        if (!settings.autoResumePlayback) return null
        val path = settings.lastSongPath(library) ?: return null
        val index = songs.indexOfFirst { it.path == path }
        if (index < 0) return null
        if (!readiness.songPathReady(path)) return null
        return index
    }

    /**
     * 发起续播；仅当确实把起播指令发出去了才返回 true。
     * 存储未就绪 / 曲目暂时不在列表时返回 false 且保留上次记录，由调用方稍后重试。
     */
    fun resumeIfNeeded(
        context: Context,
        songs: List<Song>,
        settings: SettingsRepository,
        library: LibraryKind = settings.lastActiveLibrary,
    ): Boolean {
        val index = resumeIndexFor(songs, settings, library) ?: return false
        val targetPath = songs.getOrNull(index)?.path
        ioScope.launch { PlaylistCache.saveQueue(context, songs, library) }
        val intent = Intent(context, MusicPlaybackService::class.java).apply {
            action = MusicPlaybackService.ACTION_PLAY_INDEX
            putExtra(MusicPlaybackService.EXTRA_INDEX, index)
            // 6.3.2：索引只对这里这份 list 有效，服务实际拿到的队列可能是另一份快照
            // （预热恢复的旧队列 / 过滤后的可见列表 / 缓存），必须把目标路径一起带上，
            // 服务以路径为准定位曲目，否则会播成别的歌却套用上次的秒数。
            putExtra(MusicPlaybackService.EXTRA_PATH, targetPath)
            putExtra(MusicPlaybackService.EXTRA_SEEK, settings.lastPositionMs(library))
            putExtra(MusicPlaybackService.EXTRA_LIBRARY, library.name)
        }
        return runCatching {
            PlaybackStateHolder.setResuming(true)
            ContextCompat.startForegroundService(context, intent)
            true
        }.getOrElse {
            PlaybackStateHolder.setResuming(false)
            false
        }
    }
}

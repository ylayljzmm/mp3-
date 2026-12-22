package com.suisheng.player.playback

import com.suisheng.player.model.Song

/**
 * 播放队列「按曲目路径定位索引」的纯规则（6.2）。
 *
 * 恢复播放队列（开机续播、服务预热、从缓存队列恢复）时经常拿到一个刚落盘读出的
 * `List<Song>` 和「上次播放的路径」。直接写默认 `startIndex = 0` 会让界面在服务接管前
 * 先显示队列第一首，再被下一帧纠正 —— 车机上就是「标题偶尔闪成第一首歌」。
 *
 * 统一走这里：找得到就用那个索引；找不到 / 没有记录时再退回 [fallback]（默认 0）。
 */
object QueueIndexPolicy {

    fun indexForPath(songs: List<Song>, path: String?, fallback: Int = 0): Int {
        if (songs.isEmpty()) return 0
        if (!path.isNullOrBlank()) {
            val found = songs.indexOfFirst { it.path == path }
            if (found >= 0) return found
        }
        return fallback.coerceIn(0, songs.lastIndex)
    }
}

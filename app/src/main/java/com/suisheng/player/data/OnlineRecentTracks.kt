package com.suisheng.player.data

import com.suisheng.player.model.OnlineTrackRef

/**
 * 在线「最近播放」的纯逻辑（6.2）。
 *
 * 存的是 [OnlineTrackRef]（`OnlineLibraryStore` 的 `recentTracks`，上限 [MAX] 条）；
 * 这里只做「去重前置」的列表运算，不碰文件与 Android API，单测直接喂数据。
 */
object OnlineRecentTracks {
    const val MAX = 100

    /** 同一首的判定键：同平台 + 同曲目 id；没有曲目 id 时退回本地 id。 */
    fun keyOf(ref: OnlineTrackRef): String {
        val trackId = ref.trackId.trim()
        return if (trackId.isNotEmpty()) "${ref.source}:$trackId" else "local:${ref.localId}"
    }

    /**
     * 把 [ref] 放到最前：已存在的同曲目旧记录移除（只留最新一次），
     * 结果最多 [max] 条；不修改入参列表。
     */
    fun push(current: List<OnlineTrackRef>, ref: OnlineTrackRef, max: Int = MAX): List<OnlineTrackRef> {
        val key = keyOf(ref)
        val limit = max.coerceAtLeast(1)
        val result = ArrayList<OnlineTrackRef>(minOf(limit, current.size + 1))
        result.add(ref)
        for (item in current) {
            if (result.size >= limit) break
            if (keyOf(item) == key) continue
            result.add(item)
        }
        return result
    }
}

package com.suisheng.player.playback

import com.suisheng.player.model.Song
import com.suisheng.player.pickPlaylistForPath
import com.suisheng.player.resolvePlayIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** 启动续播的曲目定位（6.3.2）：索引只对发起方列表有效，必须按路径定位到目标曲目。 */
class ResolvePlayIndexTest {

    private fun song(path: String) = Song(
        id = path.hashCode().toLong(),
        title = path.substringAfterLast('/'),
        artist = "测试",
        path = path,
        lrcPath = null,
    )

    private val raw = listOf(song("/a.mp3"), song("/b.mp3"), song("/c.mp3"), song("/d.mp3"))
    // 可见列表过滤掉了第一首，索引整体前移一位；再拿 raw 的下标去套就会播错歌
    private val visible = listOf(song("/b.mp3"), song("/c.mp3"), song("/d.mp3"))

    @Test
    fun `路径匹配优先于调用方索引`() {
        // 调用方在 visible 里算出的索引 1 指向 /c.mp3，但服务拿到的是 raw（索引 1 是 /b.mp3）
        assertEquals(2, resolvePlayIndex(raw, "/c.mp3", 1))
    }

    @Test
    fun `同序列表按路径定位等价于正确索引`() {
        assertEquals(1, resolvePlayIndex(visible, "/c.mp3", 1))
        assertEquals(0, resolvePlayIndex(visible, "/b.mp3", 0))
    }

    @Test
    fun `没有路径时退回调用方索引`() {
        assertEquals(1, resolvePlayIndex(raw, null, 1))
    }

    @Test
    fun `路径不在列表中时退回索引且不越界`() {
        assertEquals(0, resolvePlayIndex(raw, "/missing.mp3", 0))
        assertEquals(3, resolvePlayIndex(raw, "/missing.mp3", 99))
        assertEquals(2, resolvePlayIndex(raw, "/missing.mp3", 2))
    }

    @Test
    fun `空列表定位不抛异常`() {
        assertEquals(0, resolvePlayIndex(emptyList(), "/a.mp3", 5))
    }

    @Test
    fun `候选队列优先选包含目标曲目的那一份`() {
        val staleQueue = listOf(song("/x.mp3"), song("/y.mp3"))
        val candidates = listOf(staleQueue, visible, raw)
        assertSame(visible, pickPlaylistForPath(candidates, "/c.mp3"))
        assertSame(raw, pickPlaylistForPath(candidates, "/a.mp3"))
    }

    @Test
    fun `都不包含目标时退回第一份候选`() {
        val staleQueue = listOf(song("/x.mp3"))
        val candidates = listOf(staleQueue, visible)
        assertSame(staleQueue, pickPlaylistForPath(candidates, "/missing.mp3"))
        assertSame(staleQueue, pickPlaylistForPath(candidates, null))
    }
}

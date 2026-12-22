package com.suisheng.player.data

import com.suisheng.player.model.OnlineTrackRef
import org.junit.Assert.assertEquals
import org.junit.Test

/** 在线最近播放的纯逻辑（去重前置 + 上限），见 [OnlineLibraryStore.recentTracks]。 */
class OnlineRecentTracksTest {

    private fun ref(trackId: String, source: String = "netease", localId: String = "l-$trackId") =
        OnlineTrackRef(
            localId = localId,
            title = "t$trackId",
            artist = "a",
            album = "",
            source = source,
            trackId = trackId,
            picId = null,
        )

    @Test
    fun `新记录放在最前且不修改原列表`() {
        val current = listOf(ref("1"), ref("2"))
        val next = OnlineRecentTracks.push(current, ref("3"))
        assertEquals(listOf("3", "1", "2"), next.map { it.trackId })
        assertEquals(listOf("1", "2"), current.map { it.trackId })
    }

    @Test
    fun `同平台同曲目去重只留最新一次`() {
        val current = listOf(ref("1"), ref("2"), ref("3"))
        val next = OnlineRecentTracks.push(current, ref("2", localId = "another"))
        assertEquals(listOf("2", "1", "3"), next.map { it.trackId })
        assertEquals("another", next[0].localId)
    }

    @Test
    fun `不同平台同曲目 id 不算同一首`() {
        val current = listOf(ref("42", source = "kuwo"))
        val next = OnlineRecentTracks.push(current, ref("42", source = "netease"))
        assertEquals(2, next.size)
        assertEquals(listOf("netease", "kuwo"), next.map { it.source })
    }

    @Test
    fun `最多保留上限条数`() {
        val current = (1..100).map { ref(it.toString()) }
        val next = OnlineRecentTracks.push(current, ref("new"))
        assertEquals(OnlineRecentTracks.MAX, next.size)
        assertEquals("new", next.first().trackId)
        assertEquals("99", next.last().trackId)
    }

    @Test
    fun `上限参数生效且没有曲目 id 时按本地 id 去重`() {
        val a = OnlineTrackRef("local-a", "t", "a", "", "netease", "", null)
        val b = OnlineTrackRef("local-b", "t", "a", "", "netease", "", null)
        val next = OnlineRecentTracks.push(listOf(a), b, max = 2)
        assertEquals(listOf("local-b", "local-a"), next.map { it.localId })
        assertEquals("local:local-a", OnlineRecentTracks.keyOf(a))
    }
}

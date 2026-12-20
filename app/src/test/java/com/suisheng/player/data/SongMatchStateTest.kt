package com.suisheng.player.data

import com.suisheng.player.model.MatchMode
import com.suisheng.player.model.SongMatchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 24h 退避规则的边界。 */
class SongMatchStateTest {

    private val hour = 60L * 60L * 1000L

    @Test
    fun `退避窗口是 24 小时`() {
        assertEquals(24L * hour, SongMatchState.AUTO_BACKOFF_MS)
    }

    @Test
    fun `没搜到之后的 23 小时 59 分 59 秒仍在退避里`() {
        val state = SongMatchState(mode = MatchMode.AUTO, lastNoCandidateAtMs = START)
        assertTrue(state.isAutoBackoff(START + 24L * hour - 1_000L))
    }

    @Test
    fun `满 24 小时就重新允许自动搜索`() {
        val state = SongMatchState(mode = MatchMode.AUTO, lastNoCandidateAtMs = START)
        assertFalse(state.isAutoBackoff(START + 24L * hour))
        assertFalse(state.isAutoBackoff(START + 24L * hour + 1L))
    }

    @Test
    fun `刚刚没搜到的那一刻也在退避里`() {
        val state = SongMatchState(mode = MatchMode.AUTO, lastNoCandidateAtMs = START)
        assertTrue(state.isAutoBackoff(START))
    }

    @Test
    fun `时钟被回拨时不算退避`() {
        val state = SongMatchState(mode = MatchMode.AUTO, lastNoCandidateAtMs = START)
        // now < ts：宁可多搜一次，也不要因为系统时间被改过就永久搜不到词
        assertFalse(state.isAutoBackoff(START - hour))
    }

    @Test
    fun `没有退避时间戳时恒为 false`() {
        assertFalse(SongMatchState().isAutoBackoff(START))
        assertFalse(SongMatchState(mode = MatchMode.AUTO, lastNoCandidateAtMs = 0L).isAutoBackoff(START))
    }

    @Test
    fun `人工选过版本的歌不受退避影响`() {
        val state = SongMatchState(
            mode = MatchMode.CONFIRMED,
            providerId = "x",
            trackTitle = "晴天",
            lastNoCandidateAtMs = START,
        )
        assertFalse(state.isAutoBackoff(START + hour))
    }

    @Test
    fun `标了纯音乐的歌不受退避影响`() {
        val state = SongMatchState(mode = MatchMode.INSTRUMENTAL, lastNoCandidateAtMs = START)
        assertFalse(state.isAutoBackoff(START + hour))
    }

    private companion object {
        /** 固定时间戳，避免依赖真实时钟。 */
        const val START = 1_700_000_000_000L
    }
}

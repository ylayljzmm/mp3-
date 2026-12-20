package com.suisheng.player.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/** 「点某一句」的目标进度换算。 */
class LyricSeekMathTest {

    @Test
    fun `没有任何偏移时目标就是行起点加保护量`() {
        val target = LyricSeekMath.targetForLine(
            lineStartMs = 10_000L,
            lineEndMs = 13_000L,
            fileOffsetMs = 0L,
            userOffsetMs = 0L,
            durationMs = 200_000L,
        )
        assertEquals(10_020L, target)
    }

    @Test
    fun `文件内偏移为正时目标往回挪`() {
        // 正偏移 = 歌词提前 → 同样的行在音频里出现得更早
        val target = LyricSeekMath.targetForLine(10_000L, 13_000L, 500L, 0L, 200_000L)
        assertEquals(9_520L, target)
        // 目标 + 文件偏移仍落在行内（这就是保护量的作用）
        assertEquals(10_020L, target + 500L)
    }

    @Test
    fun `用户偏移为负时目标往后挪`() {
        val target = LyricSeekMath.targetForLine(10_000L, 13_000L, 0L, -300L, 200_000L)
        assertEquals(10_320L, target)
    }

    @Test
    fun `两个偏移叠加`() {
        val target = LyricSeekMath.targetForLine(10_000L, 13_000L, 500L, -300L, 200_000L)
        assertEquals(9_820L, target)
    }

    @Test
    fun `极短行的保护量被行时长一半钳住`() {
        // 行只有 5ms：保护量取 min(20, 2) = 2，否则会越过行尾
        val target = LyricSeekMath.targetForLine(5_000L, 5_005L, 0L, 0L, 200_000L)
        assertEquals(5_002L, target)
    }

    @Test
    fun `行起止相同保护量退回 20ms`() {
        val target = LyricSeekMath.targetForLine(5_000L, 5_000L, 0L, 0L, 200_000L)
        assertEquals(5_020L, target)
    }

    @Test
    fun `负目标钳到 0`() {
        val target = LyricSeekMath.targetForLine(0L, 3_000L, 1_000L, 0L, 200_000L)
        assertEquals(0L, target)
    }

    @Test
    fun `时长未知时只钳下界`() {
        val target = LyricSeekMath.targetForLine(10_000L, 13_000L, 0L, 0L, 0L)
        assertEquals(10_020L, target)
        assertEquals(0L, LyricSeekMath.targetForLine(0L, 3_000L, 1_000L, 0L, 0L))
    }

    @Test
    fun `末行不越过时长`() {
        val target = LyricSeekMath.targetForLine(200_000L, 203_000L, 0L, 0L, 200_000L)
        assertEquals(200_000L, target)
    }
}

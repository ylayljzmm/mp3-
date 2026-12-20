package com.suisheng.player.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** 滚动歌词的命中与吸附换算。 */
class LyricLayoutMathTest {

    /** 三行等高的内容：每行 100，行块中心分别是 50 / 150 / 250。 */
    private val tops = floatArrayOf(0f, 100f, 200f)
    private val heights = floatArrayOf(100f, 100f, 100f)

    @Test
    fun `视图坐标换算到内容坐标`() {
        // 视口高 400、滚动 50：手指在 y=100 处 → 内容坐标 100 - 200 + 50 = -50
        assertEquals(-50f, LyricLayoutMath.contentYAt(100f, 400, 50f), 0.001f)
        // 视口正中就是内容坐标的 scrollY
        assertEquals(50f, LyricLayoutMath.contentYAt(200f, 400, 50f), 0.001f)
    }

    @Test
    fun `命中区间是左闭右开`() {
        assertEquals(0, LyricLayoutMath.lineIndexAt(tops, heights, 0f))
        assertEquals(0, LyricLayoutMath.lineIndexAt(tops, heights, 99.9f))
        // 恰好等于下一行起点 → 归下一行
        assertEquals(1, LyricLayoutMath.lineIndexAt(tops, heights, 100f))
        assertEquals(2, LyricLayoutMath.lineIndexAt(tops, heights, 299.9f))
    }

    @Test
    fun `开头与末尾的空白返回 -1`() {
        assertEquals(-1, LyricLayoutMath.lineIndexAt(tops, heights, -1f))
        assertEquals(-1, LyricLayoutMath.lineIndexAt(tops, heights, 300f))
        assertEquals(-1, LyricLayoutMath.lineIndexAt(tops, heights, 999f))
    }

    @Test
    fun `译文行与行间空隙归原句`() {
        // 第一行 100（正文）+ 50（译文）= 150，第二行从 150 起
        val topsWithSub = floatArrayOf(0f, 150f)
        val heightsWithSub = floatArrayOf(150f, 150f)
        // 正文区
        assertEquals(0, LyricLayoutMath.lineIndexAt(topsWithSub, heightsWithSub, 40f))
        // 译文区（正文下方）
        assertEquals(0, LyricLayoutMath.lineIndexAt(topsWithSub, heightsWithSub, 120f))
        assertEquals(1, LyricLayoutMath.lineIndexAt(topsWithSub, heightsWithSub, 150f))
    }

    @Test
    fun `空表返回 -1`() {
        assertEquals(-1, LyricLayoutMath.lineIndexAt(FloatArray(0), FloatArray(0), 10f))
    }

    @Test
    fun `吸附选离视口中心最近的一行`() {
        // 中心在 180 → 离第 2 行（中心 150）最近
        assertEquals(150f, LyricLayoutMath.nearestLineOffset(tops, heights, 180f), 0.001f)
        assertEquals(50f, LyricLayoutMath.nearestLineOffset(tops, heights, 0f), 0.001f)
        assertEquals(250f, LyricLayoutMath.nearestLineOffset(tops, heights, 999f), 0.001f)
    }

    @Test
    fun `还没排版时吸附不动`() {
        assertEquals(123f, LyricLayoutMath.nearestLineOffset(FloatArray(0), FloatArray(0), 123f), 0.001f)
    }
}

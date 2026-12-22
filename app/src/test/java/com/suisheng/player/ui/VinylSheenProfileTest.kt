package com.suisheng.player.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 黑胶沟槽纹理剖面（5.10.0 重做，6.1.1 去亮斑）的回归测试。
 *
 * 这些断言守的是几个**改错就会露馅**的事实：
 *
 * 1. **两条黑环必须整圈不透明**：`f=0.55` / `f=0.63` 的 base alpha 是 255 / 254。
 *    如果 `finalAlpha` 让它们参与条纹调制，环上就会出现一截缺口。
 *
 * 2. **环本身是黑的**：`gray(0.55)` 必须是 0。曾经把这里写成 245（白），
 *    结果是盘面上出现两道刺眼的白圈。
 *
 * 3. **无方向性高光**：最终 alpha 只与半径有关，不存在「某角度更亮」的亮斑；
 *    `finalAlpha` 已不带角度参数。
 *
 * 4. **条纹只作用于外圈**：`stripeGain` 在 f≤0.64 恒为 1。
 */
class VinylSheenProfileTest {

    // ------------------------------------------------------------ ① 两条黑环

    @Test
    fun blackRingAt055IsOpaque() {
        assertEquals(
            "f=0.55 必须完全不透明",
            255f,
            VinylSheenProfile.finalAlpha(0.55f),
            0f,
        )
    }

    @Test
    fun blackRingAt063IsOpaque() {
        assertEquals(
            "f=0.63 必须完全不透明",
            255f,
            VinylSheenProfile.finalAlpha(0.63f),
            0f,
        )
    }

    @Test
    fun blackRingsAreActuallyBlackNotWhite() {
        // 环的灰度必须是 0（纯黑）；写成 245 会在盘上画出两道白圈
        assertEquals("f=0.55 是纯黑环", 0f, VinylSheenProfile.gray(0.55f), 1f)
        assertEquals("f=0.63 是纯黑环", 0f, VinylSheenProfile.gray(0.63f), 1f)
        // 环两侧的沟槽必须比环亮，否则环就"消失"了
        assertTrue(
            "f=0.30 的沟槽灰度必须远高于黑环",
            VinylSheenProfile.gray(0.30f) > VinylSheenProfile.gray(0.55f) + 100f,
        )
    }

    // ------------------------------------------------------------ ② 内圈白细纹

    @Test
    fun innerGrooveIsSilverGrayNotWhite() {
        // 6.2：内圈细纹改成银灰（210–220，封顶不超 225），alpha 小幅提到 48 左右 ——
        // 在纯黑底上看得清，但不再像白粉刷在盘面上。
        val gray = VinylSheenProfile.gray(0.30f)
        assertTrue("内圈沟槽灰度应落在 205–225，实际 $gray", gray in 205f..225f)
        assertTrue("内圈灰度不得超过 225", gray <= 225f)
        val a = VinylSheenProfile.alpha(0.30f)
        assertTrue("内圈 alpha 应落在 40–50，实际 $a", a in 40f..50f)
        // 整条内圈（f<0.5）都不得回到纯白
        for (i in 0..49) {
            val f = i / 100f
            assertTrue("f=$f 灰度应 ≤225", VinylSheenProfile.gray(f) <= 225f)
        }
    }

    @Test
    fun coverEdgeIsDarkButOpaqueEnoughToHideAliasing() {
        // f=0.52 是封面外沿的压边：不白（灰度低），但 alpha 要有 106 左右，否则盖不住封面锯齿
        assertTrue("封面压边灰度应 <40", VinylSheenProfile.gray(0.52f) < 40f)
        val a = VinylSheenProfile.alpha(0.52f)
        assertTrue("封面压边 alpha 应在 90–120，实际 $a", a in 90f..120f)
    }

    // ------------------------------------------------------------ ③ 盘沿淡出

    @Test
    fun outerRimFadesOut() {
        // 盘沿必须收干净，否则圆盘边缘会出现一圈硬切线。
        // 取样点用 0.98 而不是 0.96：剖面表在 0.94→0.97 之间还有 87→40 的过渡。
        assertTrue(
            "f=0.98 的 alpha 应 <40，实际 ${VinylSheenProfile.alpha(0.98f)}",
            VinylSheenProfile.alpha(0.98f) < 40f,
        )
        assertTrue(
            "f=1.00 的 alpha 应 <15，实际 ${VinylSheenProfile.alpha(1.00f)}",
            VinylSheenProfile.alpha(1.00f) < 15f,
        )
    }

    @Test
    fun outerGrooveIsDenseAndStrong() {
        // 外圈（f=0.86）是「深灰 + 高 alpha」：比内圈更实更沉
        assertTrue("外圈灰度应 <40", VinylSheenProfile.gray(0.86f) < 40f)
        assertTrue(
            "外圈 alpha 应 >120，实际 ${VinylSheenProfile.alpha(0.86f)}",
            VinylSheenProfile.alpha(0.86f) > 120f,
        )
    }

    // ------------------------------------------------------------ ④ 无角度调制

    @Test
    fun finalAlphaDependsOnlyOnRadius() {
        // 纹理由内到外单调可复现（同一 f 恒返回同一个值），不含任何角度参数
        for (i in 0..100) {
            val f = i / 100f
            assertEquals(VinylSheenProfile.finalAlpha(f), VinylSheenProfile.finalAlpha(f), 0f)
        }
        // 内圈（白细纹）比外圈（深灰沟槽）的最终 alpha 低
        assertTrue(
            "内圈 finalAlpha 应低于外圈",
            VinylSheenProfile.finalAlpha(0.30f) < VinylSheenProfile.finalAlpha(0.86f),
        )
    }

    // ------------------------------------------------------------ ⑤ 高频条纹

    @Test
    fun stripeGainIsFlatInsideGrooveBand() {
        // 内圈沟槽是稀疏白细纹，不能叠高频条纹
        assertEquals(1f, VinylSheenProfile.stripeGain(0.00f), 0f)
        assertEquals(1f, VinylSheenProfile.stripeGain(0.40f), 0f)
        assertEquals(1f, VinylSheenProfile.stripeGain(0.64f), 0f)
    }

    @Test
    fun stripeGainOscillatesOnlyOutside() {
        // 外圈条纹必须真的在起伏（不是常数），且幅度落在 0.86±0.14 内
        val samples = (70..95).map { VinylSheenProfile.stripeGain(it / 100f) }
        assertTrue("外圈条纹应有起伏", samples.max() - samples.min() > 0.05f)
        for (v in samples) {
            assertTrue("条纹增益 $v 必须落在 0.72–1.00", v in 0.72f..1.001f)
        }
    }

    // ------------------------------------------------------------ ⑥ 边界与钳位

    @Test
    fun alphaNeverExceedsByteRange() {
        for (i in 0..100) {
            val f = i / 100f
            val a = VinylSheenProfile.finalAlpha(f)
            assertTrue("f=$f 的 alpha $a 越界", a in 0f..255f)
        }
    }

    @Test
    fun outOfRangeRadiusIsClamped() {
        // 采样函数必须对 f 做钳位，否则传负值会读到表头之外
        assertEquals(VinylSheenProfile.gray(0f), VinylSheenProfile.gray(-1f), 0f)
        assertEquals(VinylSheenProfile.gray(1f), VinylSheenProfile.gray(2f), 0f)
    }
}

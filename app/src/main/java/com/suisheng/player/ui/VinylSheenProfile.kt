package com.suisheng.player.ui

import kotlin.math.cos

/**
 * 黑胶沟槽纹理剖面（纯数据，无 Android 依赖，便于 JVM 单测）。
 *
 * ## 视觉逻辑
 *
 * 盘面是纯黑底，沟槽纹理由径向剖面叠在底上，三层观感：
 *  ① 内圈 f<0.50：沟槽是**银灰细纹**（灰度 210–220，封顶不超 225）但 alpha 较低（12–48）——
 *     半透明银灰线叠在纯黑盘面上 → 细灰纹，比纯白柔和、不发粉；
 *  ② f=0.55 / f=0.63：**不透明纯黑环**，作用是在视觉上把内圈和外圈**切开**；
 *  ③ f>0.64：沟槽变成**深灰**（RGB 14–37）但 alpha 很高（66–216）——
 *     读起来是更实更沉的深色沟槽。
 *
 * ## 两个调制
 *
 * 1. **径向剖面**（[PLATE]）：`(f, gray, alpha)` 三元组，按 f 线性插值。
 * 2. **高频条纹**（[stripeGain]）：f>0.64 之后叠加 `0.86 + 0.14·cos(2πf·110)`，
 *    让外圈沟槽密集起来。
 *
 * ## 为什么没有角度调制（6.1.1）
 *
 * 旧版曾按方位角叠一个「斜光」增益，亮部固定在某一个角度；纹理跟着盘转，
 * 观感就是一道亮斑每圈扫过盘面（像探照灯）。现在去掉角度调制，纹理**径向对称**：
 * 沟槽一圈均匀，旋转时不再有亮斑；转动感只来自封面本身。
 *
 * ## 为什么环不参与调制
 *
 * [finalAlpha] 对 base alpha ≥ 250 的采样点直接返回 255：纯黑环必须整圈都是
 * 不透明黑，否则会被条纹压出缺口。
 */
object VinylSheenProfile {

    /**
     * 径向剖面 `(f, gray, alpha)`；f 从盘心 0.00 到盘沿 1.00。
     *
     * gray 是灰度值（R=G=B），alpha 是半透明度。两条黑环的 alpha 分别是 255 / 254。
     */
    private val PLATE: Array<FloatArray> = arrayOf(
        floatArrayOf(0.00f, 215f, 12f),
        floatArrayOf(0.06f, 215f, 13f),
        floatArrayOf(0.10f, 215f, 15f),
        floatArrayOf(0.16f, 215f, 25f),
        floatArrayOf(0.22f, 215f, 35f),
        floatArrayOf(0.30f, 214f, 48f),
        floatArrayOf(0.36f, 208f, 46f),
        floatArrayOf(0.42f, 198f, 38f),
        floatArrayOf(0.46f, 186f, 31f),
        floatArrayOf(0.50f, 120f, 40f),
        // 封面外侧的压边：不算白，但也不是黑，106 这个 alpha 是用来压住封面锯齿的
        floatArrayOf(0.52f, 18f, 106f),
        // ① 不透明纯黑分隔环
        floatArrayOf(0.545f, 10f, 190f),
        floatArrayOf(0.55f, 0f, 255f),
        floatArrayOf(0.558f, 8f, 170f),
        floatArrayOf(0.60f, 25f, 78f),
        // ② 不透明纯黑分隔环
        floatArrayOf(0.628f, 6f, 205f),
        floatArrayOf(0.63f, 0f, 254f),
        floatArrayOf(0.638f, 10f, 180f),
        floatArrayOf(0.66f, 30f, 66f),
        floatArrayOf(0.70f, 37f, 71f),
        floatArrayOf(0.74f, 30f, 80f),
        floatArrayOf(0.78f, 25f, 95f),
        floatArrayOf(0.82f, 22f, 120f),
        floatArrayOf(0.86f, 19f, 156f),
        floatArrayOf(0.90f, 14f, 119f),
        floatArrayOf(0.94f, 28f, 87f),
        floatArrayOf(0.97f, 30f, 40f),
        floatArrayOf(1.00f, 20f, 9f),
    )

    /** base alpha 达到这个值就认定是黑环，整圈不参与条纹调制。 */
    private const val RING_ALPHA = 250f

    /** 高频条纹只作用在外圈（内圈沟槽是稀疏的白细纹）。 */
    private const val STRIPE_START_F = 0.64f

    /** 外圈条纹圈数：每 1% 半径约一条。 */
    private const val STRIPE_FREQUENCY = 110f

    /** 径向灰度（线性插值）。 */
    fun gray(f: Float): Float = sample(f, 1)

    /** 径向 alpha（**未**做条纹调制，即剖面表里的原值）。 */
    fun alpha(f: Float): Float = sample(f, 2)

    /** 外圈高频条纹增益（f≤0.64 恒为 1，不改变内圈）。 */
    fun stripeGain(f: Float): Float {
        if (f <= STRIPE_START_F) return 1f
        return 0.86f + 0.14f * cos((2.0 * Math.PI * f * STRIPE_FREQUENCY).toDouble()).toFloat()
    }

    /**
     * 最终像素 alpha：`baseAlpha · 条纹增益`，钳到 0–255。
     *
     * 黑环（base alpha ≥ 250）**直接返回 255**，不参与任何调制。
     * 与方位角无关 —— 径向对称，旋转时不会出现跟着盘转的亮斑。
     */
    fun finalAlpha(f: Float): Float {
        val base = alpha(f)
        if (base >= RING_ALPHA) return 255f
        return (base * stripeGain(f)).coerceIn(0f, 255f)
    }

    // ------------------------------------------------------------------ 内部

    private fun sample(f: Float, column: Int): Float {
        val clamped = f.coerceIn(0f, 1f)
        val first = PLATE.first()
        if (clamped <= first[0]) return first[column]
        for (i in 1 until PLATE.size) {
            val hi = PLATE[i]
            if (clamped > hi[0]) continue
            val lo = PLATE[i - 1]
            val span = hi[0] - lo[0]
            if (span <= 0f) return hi[column]
            val t = (clamped - lo[0]) / span
            return lo[column] + (hi[column] - lo[column]) * t
        }
        return PLATE.last()[column]
    }
}

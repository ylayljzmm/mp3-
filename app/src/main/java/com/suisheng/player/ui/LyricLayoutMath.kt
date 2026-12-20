package com.suisheng.player.ui

/**
 * 滚动歌词的**命中与吸附**换算（纯 Kotlin，无 Android 依赖）。
 *
 * 与 `ScrollLyricView` 的 `lineTops` / `lineHeights` 同口径：那两个数组是「内容坐标系」，
 * 视口中心固定在内容坐标的 `scrollY` 处。所以要把手指的 y 换算成内容坐标，
 * 需要 `y − 视口高/2 + scrollY`。这三个式子写错任何一个的表现都是「点到的不是那一句」。
 */
object LyricLayoutMath {

    /** 视图坐标 → 内容坐标（视口中心在内容坐标的 [scrollY] 处）。 */
    fun contentYAt(viewY: Float, viewHeight: Int, scrollY: Float): Float =
        viewY - viewHeight / 2f + scrollY

    /**
     * 内容坐标落在哪一行。
     *
     * 区间是**左闭右开** `[top, top+height)`：行高里已经含了译文 / 注音与行距，
     * 所以译注行与行间空隙天然归到所属的原句（用户点译文 = 点原句）。
     * 越界（首行之前 / 末行之后的空白）返回 -1 —— 有词时点空白不做任何事。
     */
    fun lineIndexAt(lineTops: FloatArray, lineHeights: FloatArray, contentY: Float): Int {
        for (i in lineTops.indices) {
            if (contentY >= lineTops[i] && contentY < lineTops[i] + lineHeights[i]) return i
        }
        return -1
    }

    /**
     * 松手后的吸附目标：离视口中心最近的那一行（按行块中心算）。
     *
     * 只吸附不甩惯性 —— 车上一抖，惯性能把列表甩出十几行，比「停在半行之间」恼人得多。
     * 空表（还没排版）直接返回 [scrollY]，调用方据此不动。
     */
    fun nearestLineOffset(lineTops: FloatArray, lineHeights: FloatArray, scrollY: Float): Float {
        if (lineTops.isEmpty()) return scrollY
        var best = 0
        var bestDist = Float.MAX_VALUE
        for (i in lineTops.indices) {
            val center = lineTops[i] + lineHeights[i] / 2f
            val d = kotlin.math.abs(center - scrollY)
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return lineTops[best] + lineHeights[best] / 2f
    }
}

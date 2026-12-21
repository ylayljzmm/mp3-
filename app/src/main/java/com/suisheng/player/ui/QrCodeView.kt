package com.suisheng.player.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.suisheng.player.util.QrEncoder

/**
 * 二维码绘制视图（6.1 扫码登录）。
 *
 * ## 可扫性硬约束（设计规格）
 *
 * - **纯白底 + 纯黑模块**，不随主题变色（深色主题下也是白底黑码）；
 * - 四周留 **4 个模块宽**的静区（画在视图内部的白色区域里）；
 * - 模块按整像素对齐、不抗锯齿、不做圆角 / 渐变 / 阴影，避免相邻模块糊在一起；
 * - 视图本身由布局固定为 264dp 见方（≥ 设计要求的 240dp）。
 *
 * 矩阵为 null（生成中 / 已过期）时只画一块纯白，不留「半张码」。
 */
class QrCodeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var matrix: QrEncoder.QrMatrix? = null

    private val whitePaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        isAntiAlias = false
    }
    private val blackPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
        isAntiAlias = false
    }

    fun setMatrix(value: QrEncoder.QrMatrix?) {
        matrix = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), whitePaint)

        val qr = matrix ?: return
        val totalModules = qr.size + QUIET_ZONE_MODULES * 2
        val module = minOf(w, h) / totalModules
        if (module <= 0) return

        val qrPx = module * totalModules
        val left = (w - qrPx) / 2 + QUIET_ZONE_MODULES * module
        val top = (h - qrPx) / 2 + QUIET_ZONE_MODULES * module

        for (y in 0 until qr.size) {
            var x = 0
            while (x < qr.size) {
                if (!qr.modules[y][x]) {
                    x++
                    continue
                }
                val start = x
                while (x < qr.size && qr.modules[y][x]) x++
                canvas.drawRect(
                    (left + start * module).toFloat(),
                    (top + y * module).toFloat(),
                    (left + x * module).toFloat(),
                    (top + (y + 1) * module).toFloat(),
                    blackPaint,
                )
            }
        }
    }

    companion object {
        private const val QUIET_ZONE_MODULES = 4
    }
}

package com.suisheng.player.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import androidx.annotation.ColorInt
import com.google.android.material.color.MaterialColors
import com.suisheng.player.R
import com.suisheng.player.data.SettingsRepository
import com.suisheng.player.model.LrcLine
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** 歌词区底部那一条提示（「找到 3 个可能 · 点此确认」这类）。 */
data class LyricNotice(
    val text: String,
    /** false = 只显示不响应点击（例如「正在找歌词…」）。 */
    val clickable: Boolean = true,
)

/**
 * 滚动歌词。
 *
 * ## 两种状态，没有计时器
 *
 * - **FOLLOW**：滚动位置只由播放进度决定（当前句始终在视口中心）；
 * - **BROWSING**：用户上下拖过歌词，滚动位置只由用户决定。
 *
 * 6.0 把 5.x 那套「抬手 0.9/帧回弹 ≈0.8s 自动弹回」整段删掉了：车上读词的时候
 * 它自己弹走是最恼人的事。现在**只有 5 个事件会回到跟随**：点「回到当前」、
 * 点某一行（点了就要从那句开始唱）、拖进度条松手、切歌 / 歌词被换、离开播放页再回来。
 *
 * ## 为什么「回到当前」和提示条是自绘的
 *
 * 它们是这个 View 内部的浮层，不是布局节点：播放页的两份 `fragment_player.xml`
 * （横屏双栏 / 竖屏三页）一个字节都不用改，两边的 id 集合也天然保持一致。
 * 代价是它们不进无障碍焦点树 —— 所以 `contentDescription` 会同步成提示文本，
 * 并且「更多 › 歌曲匹配」是同一个面板的另一条入口。
 *
 * ## 手势是显式阈值，不借助系统的手势识别器
 *
 * 长按门槛从 500ms 提到 700ms 且要求位移 <8dp（车上颠一下就会误触「重新搜歌词」），
 * 单击要能区分「点行」和「拖一下」。这些阈值必须是**我们自己**的常量 ——
 * 交给系统的手势识别器就只能吃它的默认值。
 *
 * 按下时**绝不**禁止父容器拦截：播放页把歌词放在 `SwipeDeckLayout` 里，横向滑动是
 * 翻页手势；一旦在 DOWN 就抢走事件，deck 永远收不到横向事件。纵向不受影响 ——
 * deck 只在「横移 > 纵移 × 1.5」时拦截。
 */
class ScrollLyricView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** 用户点了某一行（译注行 / 行内空隙已归原句）。index 为 lines 下标。 */
    var onLineTap: ((index: Int, line: LrcLine) -> Unit)? = null

    /** 点了提示条，或点了「无歌词时的空白区」：由播放页决定是开匹配面板还是撤销纯音乐标记。 */
    var onNoticeTap: (() -> Unit)? = null

    private val settings = SettingsRepository(context)
    private val sungPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val nextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pendingPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 自绘浮层用的画笔（与歌词正文的画笔分开，互不影响各自的 textSize / color）。 */
    private val overlayBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val overlayTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val overlayMeasurePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var lines: List<LrcLine> = emptyList()

    /** 每行歌词在内容中的起始偏移与高度：按实际换行数累计，行距由设置系数控制 */
    private var lineTops = FloatArray(0)
    private var lineHeights = FloatArray(0)

    /**
     * 每行**正文**部分的高度（不含译注行）。
     *
     * 与 [lineHeights] 分开存是因为绘制时要算正文的中心点：`drawKaraokeLine` /
     * `drawWrappedStaticLine` 都是「按中心 Y 居中画」，一个块里既有正文又有译注时，
     * 用整块的中心去画正文会让正文整体下移半行。
     */
    private var mainHeights = FloatArray(0)

    /** [ensureLayout] 算出的换行宽度，绘制译注行时复用（两处必须同口径）。 */
    private var layoutMaxWidth = 0f
    private var layoutWidth = -1
    private var layoutIndex = -2
    private var layoutKey = -1f

    /** 每侧水平内缩（px）：换行测量与绘制共用，见 [renderInsetPx] */
    private var cachedInsetPx = 0f
    private var renderInsetResolved = false

    /**
     * 是否启用「按行渐隐」。5.5.0 起不再用色块遮罩，只把颜色当作开关：
     * 传 `Color.TRANSPARENT` 关闭，其余任何颜色都表示启用。
     */
    private var fadeEnabled: Boolean = false

    private var targetPositionMs = 0L
    private var displayPositionMs = 0f

    /** FOLLOW 专用的滚动位置（由播放进度算出）。 */
    private var smoothScrollY = 0f
    private var targetScrollY = 0f

    private enum class Mode { FOLLOW, BROWSING }

    private var mode = Mode.FOLLOW

    /** BROWSING 唯一可视位置：不再与播放进度混合，也不参与任何衰减。 */
    private var browseScrollY = 0f

    private var notice: LyricNotice? = null

    /** 点行后的短暂高亮（300ms 作确认），与当前播放行的高亮叠加。 */
    private var highlightIndex = -1

    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var downAt = 0L
    private var longPressed = false
    private var animating = false
    private var snapAnimator: ValueAnimator? = null

    private val dragSlopPx: Float = dp(DRAG_SLOP_DP)

    /**
     * 长按：位移 <8dp 且按住 700ms 才触发（既有功能「重新搜索歌词」）。
     *
     * BROWSING 下不触发 —— 那时手指在浏览，弹一个输入框会打断阅读。
     */
    private val longPressRunnable = Runnable {
        if (mode == Mode.BROWSING || dragging) return@Runnable
        longPressed = true
        performLongClick()
    }

    private val clearHighlightRunnable = Runnable {
        highlightIndex = -1
        invalidate()
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animating) return
            val smooth = settings.smoothLyrics
            val lerp = if (smooth) 0.18f else 1f
            displayPositionMs += (targetPositionMs - displayPositionMs) * lerp
            computeTargetScroll()
            smoothScrollY += (targetScrollY - smoothScrollY) * lerp
            invalidate()
            if (smooth && (abs(targetPositionMs - displayPositionMs) > 8f ||
                    abs(targetScrollY - smoothScrollY) > 0.5f)
            ) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                displayPositionMs = targetPositionMs.toFloat()
                smoothScrollY = targetScrollY
                animating = false
            }
        }
    }

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
    }

    // ---------------------------------------------------------------- 对外接口

    fun update(lines: List<LrcLine>, positionMs: Long) {
        // 按**引用**判断「换了一份歌词」而不是比行数：两份行数相同、内容不同的歌词互换
        // （「用这一版」正是这种场景）沿用旧 lineTops 会让点行命中全错位。
        val changed = this.lines !== lines
        if (changed) {
            invalidateLayout()
            if (mode == Mode.BROWSING) resetToFollow()
        }
        this.lines = lines
        targetPositionMs = positionMs
        if (!settings.smoothLyrics) {
            displayPositionMs = positionMs.toFloat()
            computeTargetScroll()
            // 只更新 FOLLOW 用的目标值；BROWSING 下它不参与绘制
            smoothScrollY = targetScrollY
            invalidate()
            return
        }
        computeTargetScroll()
        startAnimating()
    }

    fun refreshStyle() {
        invalidateLayout()
        if (mode == Mode.BROWSING) browseScrollY = clampBrowse(browseScrollY)
        invalidate()
    }

    /** 设置底部提示条；传 null 收起。 */
    fun setNotice(notice: LyricNotice?) {
        if (this.notice == notice) return
        this.notice = notice
        contentDescription = notice?.text
        invalidate()
    }

    /**
     * 点某行后由播放页立刻告知「目标行」：乐观对齐，不等服务下一帧。
     *
     * 参数是**生效时间**（行起点 + 保护量 + 偏移），也就是播放器 seek 完成后
     * 时间轴应该读到的值。
     */
    fun hintPosition(effectiveMs: Long) {
        targetPositionMs = effectiveMs
        if (mode == Mode.FOLLOW) {
            computeTargetScroll()
            startAnimating()
        }
    }

    /** 回到跟随（5 个事件统一走这里）。平滑开关开 → 约 300ms 缓动；关 → 立即到位。 */
    fun returnToFollow() {
        snapAnimator?.cancel()
        snapAnimator = null
        if (mode != Mode.BROWSING) return
        mode = Mode.FOLLOW
        if (lines.isEmpty()) {
            smoothScrollY = 0f
            invalidate()
            return
        }
        // 从浏览位置出发，避免「跳一下」
        smoothScrollY = browseScrollY
        computeTargetScroll()
        if (settings.smoothLyrics) {
            startAnimating()
        } else {
            smoothScrollY = targetScrollY
            invalidate()
        }
    }

    /** 复位：切歌 / 重载 / onSizeChanged / 离开播放页。[immediate] 时不走动画。 */
    fun resetToFollow(immediate: Boolean = false) {
        snapAnimator?.cancel()
        snapAnimator = null
        removeCallbacks(clearHighlightRunnable)
        highlightIndex = -1
        val wasBrowsing = mode == Mode.BROWSING
        mode = Mode.FOLLOW
        if (lines.isEmpty()) {
            smoothScrollY = 0f
            browseScrollY = 0f
            invalidate()
            return
        }
        if (wasBrowsing) smoothScrollY = browseScrollY
        computeTargetScroll()
        if (immediate || !settings.smoothLyrics) {
            displayPositionMs = targetPositionMs.toFloat()
            smoothScrollY = targetScrollY
            invalidate()
        } else {
            startAnimating()
        }
    }

    // ---------------------------------------------------------------- 触摸

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastY = event.y
                downAt = event.eventTime
                dragging = false
                longPressed = false
                removeCallbacks(longPressRunnable)
                postDelayed(longPressRunnable, LONG_PRESS_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (!dragging && abs(dy) >= dragSlopPx && abs(dy) > abs(dx)) {
                    dragging = true
                    removeCallbacks(longPressRunnable)
                    if (mode == Mode.FOLLOW) {
                        // 进入浏览态的这一刻把跟随位置接过来，手指不会看到跳变
                        mode = Mode.BROWSING
                        browseScrollY = smoothScrollY
                    }
                }
                if (dragging) {
                    // 增量拖动（手指往上 → 内容往上 → 滚动值变大）
                    browseScrollY = clampBrowse(browseScrollY - (event.y - lastY))
                    invalidate()
                }
                lastY = event.y
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val moved = hypot(event.x - downX, event.y - downY)
                if (dragging) {
                    snapToNearestLine()
                } else if (!longPressed && event.eventTime - downAt < TAP_MAX_MS && moved < dragSlopPx) {
                    handleTap(event.x, event.y)
                }
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                // 父容器（横滑翻页）抢走了事件：停在原地，吸附一次，不改状态机
                removeCallbacks(longPressRunnable)
                dragging = false
                if (mode == Mode.BROWSING) snapToNearestLine()
            }
        }
        return true
    }

    /** 浏览位置的上下界：首行中心 ~ 末行中心（不允许把内容拖出「没有一行在中心」的状态）。 */
    private fun clampBrowse(v: Float): Float {
        if (lines.isEmpty() || lineTops.size < lines.size) return v
        val min = offsetForLine(0)
        val max = offsetForLine(lines.lastIndex)
        return if (min <= max) v.coerceIn(min, max) else v
    }

    /** 松手吸附：最近的一行居中，≤200ms 缓动，**没有惯性**（车上一抖不能飞十几行）。 */
    private fun snapToNearestLine() {
        if (lines.isEmpty() || lineTops.size < lines.size) return
        val target = clampBrowse(LyricLayoutMath.nearestLineOffset(lineTops, lineHeights, browseScrollY))
        snapAnimator?.cancel()
        if (abs(target - browseScrollY) < 0.5f) {
            browseScrollY = target
            invalidate()
            return
        }
        snapAnimator = ValueAnimator.ofFloat(browseScrollY, target).apply {
            duration = SNAP_MS
            addUpdateListener { anim ->
                if (mode != Mode.BROWSING) return@addUpdateListener
                browseScrollY = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun handleTap(x: Float, y: Float) {
        ensureHitLayout()
        // 命中优先级：模式切换按钮 > 提示条 > 歌词行 > 空白
        if (mode == Mode.BROWSING && returnButtonRect().contains(x, y)) {
            returnToFollow()
            return
        }
        if (notice?.clickable == true && noticeRect().contains(x, y)) {
            onNoticeTap?.invoke()
            return
        }
        if (lines.isEmpty()) {
            // 无歌词：整块可点（入口 2 —— 点歌词区打开歌曲匹配）
            onNoticeTap?.invoke()
            return
        }
        val idx = LyricLayoutMath.lineIndexAt(
            lineTops,
            lineHeights,
            LyricLayoutMath.contentYAt(y, height, scrollY()),
        )
        if (idx in lines.indices) {
            highlightIndex = idx
            removeCallbacks(clearHighlightRunnable)
            postDelayed(clearHighlightRunnable, HIGHLIGHT_MS)
            returnToFollow()
            onLineTap?.invoke(idx, lines[idx])
            performClick()
        }
        // 有词时点开头/末尾的空白：无操作（不让「点了没反应」变成「莫名跳走」）
    }

    /** 命中测试要用到最新的行位置：还没画过（或刚换歌词）时先排一次版。 */
    private fun ensureHitLayout() {
        if (lines.isEmpty() || width <= 0) return
        if (lineTops.size < lines.size) {
            ensureLayout(currentStyle(), findIndex(displayPositionMs.toLong()), width)
        }
    }

    // ---------------------------------------------------------------- 生命周期

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidateLayout()
        resetToFollow(immediate = true)
    }

    override fun onDetachedFromWindow() {
        animating = false
        snapAnimator?.cancel()
        snapAnimator = null
        removeCallbacks(longPressRunnable)
        removeCallbacks(clearHighlightRunnable)
        mode = Mode.FOLLOW
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    private fun startAnimating() {
        if (animating) return
        animating = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun invalidateLayout() {
        layoutWidth = -1
        layoutIndex = -2
        layoutKey = -1f
    }

    // ---------------------------------------------------------------- 样式 / 排版

    private fun currentStyle(): LyricRenderer.Style = LyricRenderer.styleFrom(
        context, settings, resources.displayMetrics.scaledDensity, forPlayer = true,
        insetPx = renderInsetPx()
    )

    /**
     * 换行与绘制共用的每侧水平内缩（px）。
     *
     * 以前渲染层写死 `24f`、换行层只减 `paddingLeft/Right`，两个出口口径不一致，
     * 超长行会出现「测量两行、只画一行」。现在两边都走 `maxTextWidth − 2 × insetPx`，
     * 内缩值由布局令牌 `@dimen/lyric_render_inset` 给（本期为 0dp，只打通注入链路）。
     */
    private fun renderInsetPx(): Float {
        if (!renderInsetResolved) {
            cachedInsetPx = resources.getDimension(R.dimen.lyric_render_inset)
            renderInsetResolved = true
        }
        return cachedInsetPx
    }

    /**
     * 传 `Color.TRANSPARENT` 关闭按行渐隐，其余颜色开启（`05 §6`）。
     *
     * 5.5.0 起**语义变了但签名没变**：原来是「用这个颜色画上下 96dp 的不透明遮罩」，
     * 那个做法在播放页上必然对不上色 —— 真实背景是双径向色块加两层 scrim，
     * `colorSurface` 永远不是屏幕上那个像素色。现在这个颜色只当开关用
     * （3 个调用方不用改），渐隐改成按行透明度实现。
     */
    fun setFadeColor(@ColorInt color: Int) {
        val enabled = color != Color.TRANSPARENT
        if (fadeEnabled == enabled) return
        fadeEnabled = enabled
        invalidate()
    }

    private fun textPaddingPx(): Float = paddingLeft.toFloat() + paddingRight.toFloat()

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    /**
     * 行高 = 换行行数 × ROW_RATIO 倍字号 + 行距；
     * 行距 = (设置系数 - ROW_RATIO) × 字号，系数 2.4 时单行占 2.4 倍字号。
     */
    private fun ensureLayout(style: LyricRenderer.Style, idx: Int, viewWidth: Int) {
        if (viewWidth <= 0) return
        val key = style.currentSizePx * 31.7f +
            style.nextSizePx * 17.3f +
            style.otherSizePx * 11.9f +
            style.lineSpacing * 7.7f +
            style.maxVisualLines * 3.1f +
            style.insetPx * 5.3f +
            // 译文 / 注音开关一变，每行占的高度就变了，必须重排
            subLineFlags() * 1.7f
        if (viewWidth == layoutWidth && idx == layoutIndex && key == layoutKey &&
            lineTops.size == lines.size
        ) {
            return
        }
        layoutWidth = viewWidth
        layoutIndex = idx
        layoutKey = key
        lineTops = FloatArray(lines.size)
        lineHeights = FloatArray(lines.size)
        mainHeights = FloatArray(lines.size)
        if (lines.isEmpty()) return

        measurePaint.typeface = style.typeface
        // 换行宽度与 LyricRenderer 的绘制宽度必须是同一口径：两边都减 `2 × insetPx`。
        val maxTextWidth = (viewWidth - textPaddingPx() - 2 * style.insetPx)
            .coerceAtLeast(dp(48f))
        layoutMaxWidth = maxTextWidth
        val gapRatio = (style.lineSpacing - ROW_RATIO).coerceAtLeast(0f)
        var y = 0f
        for (i in lines.indices) {
            val size = when {
                i == idx -> style.currentSizePx
                abs(i - idx) == 1 -> style.nextSizePx
                else -> style.otherSizePx
            }
            measurePaint.textSize = size
            val mainRows = countRows(lines[i].text, maxTextWidth, style.maxVisualLines)
            val mainHeight = mainRows * size * ROW_RATIO
            val subHeight = subLinesHeight(lines[i], size, maxTextWidth)
            val height = mainHeight + subHeight + size * gapRatio
            lineTops[i] = y
            lineHeights[i] = height
            mainHeights[i] = mainHeight
            y += height
        }
    }

    /** 译文 / 注音两个开关的位掩码；参与 [layoutKey]，任一翻转都要重排。 */
    private fun subLineFlags(): Int {
        var flags = 0
        if (settings.lyricShowPhonetic) flags = flags or 1
        if (settings.lyricShowTranslation) flags = flags or 2
        return flags
    }

    /**
     * 一行要额外画出来的译注行，顺序固定 **注音 → 译文**。
     *
     * 与 `LrcLine.displayLines` 的顺序一致（那边是 原文 → 注音 → 译文，原文由调用方
     * 自己先画）。没有数据就不产生空行，行高也就不会多算。
     */
    private fun subTexts(line: LrcLine): List<String> {
        val out = ArrayList<String>(2)
        if (settings.lyricShowPhonetic) line.phonetic?.takeIf { it.isNotBlank() }?.let(out::add)
        if (settings.lyricShowTranslation) line.translation?.takeIf { it.isNotBlank() }?.let(out::add)
        return out
    }

    /** 译注行占的总高度（可能被折成多行）。测量用的 textSize 会在调用方之后再设回去。 */
    private fun subLinesHeight(line: LrcLine, mainSize: Float, maxWidth: Float): Float {
        val subs = subTexts(line)
        if (subs.isEmpty()) return 0f
        val subSize = mainSize * SUB_TEXT_RATIO
        measurePaint.textSize = subSize
        var sum = 0f
        for (text in subs) {
            val rows = countRows(text, maxWidth, SUB_MAX_ROWS)
            sum += rows * subSize * SUB_ROW_RATIO
        }
        return sum
    }

    private fun countRows(text: String, maxWidth: Float, maxRows: Int): Int {
        if (text.isEmpty() || maxWidth <= 0f) return 1
        var start = 0
        var rows = 0
        while (start < text.length && rows < maxRows) {
            val count = measurePaint.breakText(text, start, text.length, true, maxWidth, null)
            if (count <= 0) break
            start += count
            rows++
        }
        return rows.coerceAtLeast(1)
    }

    private fun computeTargetScroll() {
        if (lines.isEmpty()) {
            targetScrollY = 0f
            return
        }
        val pos = if (settings.smoothLyrics) targetPositionMs else displayPositionMs.toLong()
        val idx = findIndex(pos)
        ensureLayout(currentStyle(), idx, width)
        targetScrollY = offsetForLine(idx)
    }

    private fun offsetForLine(idx: Int): Float {
        if (idx !in lineTops.indices) return 0f
        return lineTops[idx] + lineHeights[idx] / 2f
    }

    /** 绘制用的滚动位置：浏览态只认用户拖出来的值，跟随态只认进度算出来的值。 */
    private fun scrollY(): Float = if (mode == Mode.BROWSING) browseScrollY else smoothScrollY

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        drawLyrics(canvas)
    }

    private fun drawLyrics(canvas: Canvas) {
        super.onDraw(canvas)
        val style = currentStyle()

        if (lines.isEmpty()) {
            // 有提示条时不再画占位虚线：两者都在中间，叠起来像乱码
            if (notice == null) {
                LyricRenderer.drawWrappedStaticLine(
                    canvas, LyricRenderer.PLACEHOLDER_LINE, height / 2f, pendingPaint, style, width.toFloat(),
                    style.pendingColor, style.otherSizePx, 2
                )
            }
            drawOverlays(canvas)
            return
        }

        val idx = findIndex(displayPositionMs.toLong())
        ensureLayout(style, idx, width)
        val scroll = scrollY()
        val maxTextWidth = layoutMaxWidth

        for (i in lines.indices) {
            val blockTop = height / 2f - scroll + lineTops[i]
            val blockCenterY = blockTop + lineHeights[i] / 2f
            if (blockCenterY < -lineHeights[i] || blockCenterY > height + lineHeights[i]) continue

            val alpha = lineAlpha(blockCenterY)
            // 正文按**正文自己**的中心画，不是整块的中心：有译注行时整块更高，
            // 用整块中心会让正文整体下移半行。
            val mainCenterY = blockTop + mainHeights[i] / 2f
            val size = when {
                i == idx -> style.currentSizePx
                abs(i - idx) == 1 -> style.nextSizePx
                else -> style.otherSizePx
            }
            val baseColor = if (i < idx) style.nextLineColor else style.pendingColor
            // 刚点过的那一行短暂用高亮色画，作为「点了这一句」的确认；
            // 当前播放行（i == idx）本来就由卡拉 OK 擦除画成高亮态，不用再叠一层。
            val drawColor = if (i == highlightIndex && i != idx) style.highlightColor else baseColor
            if (i == idx) {
                LyricRenderer.drawKaraokeLine(
                    canvas, lines[i], displayPositionMs, mainCenterY,
                    style, width.toFloat(), sungPaint, pendingPaint, alpha
                )
            } else {
                LyricRenderer.drawWrappedStaticLine(
                    canvas, lines[i].text, mainCenterY, nextPaint, style,
                    width.toFloat(), drawColor, size, style.maxVisualLines, alpha
                )
            }

            // 译注行：正文下方依次排，不参与卡拉 OK 擦除（译文跟着逐字擦会很怪）。
            val subs = subTexts(lines[i])
            if (subs.isEmpty()) continue
            val subSize = size * SUB_TEXT_RATIO
            val subColor = drawColor
            val subAlpha = (alpha * SUB_ALPHA_RATIO).toInt().coerceIn(0, 255)
            var y = blockTop + mainHeights[i]
            for (text in subs) {
                measurePaint.textSize = subSize
                val rows = countRows(text, maxTextWidth, SUB_MAX_ROWS)
                val subHeight = rows * subSize * SUB_ROW_RATIO
                LyricRenderer.drawWrappedStaticLine(
                    canvas, text, y + subHeight / 2f, pendingPaint, style,
                    width.toFloat(), subColor, subSize, SUB_MAX_ROWS, subAlpha
                )
                y += subHeight
            }
        }
        drawOverlays(canvas)
    }

    /**
     * 自绘浮层：「回到当前」+ 提示条。
     *
     * 两个矩形的坐标**只依赖 height / paddingBottom**，不掺任何滚动量 ——
     * 所以它们不随内容滚动，也不会在浏览时被挤走。
     */
    private fun drawOverlays(canvas: Canvas) {
        if (height <= 0) return
        if (mode == Mode.BROWSING && lines.isNotEmpty()) drawReturnButton(canvas)
        notice?.let { drawNotice(canvas, it) }
    }

    /** 「回到当前」：仅浏览态出现，底部居中，不随内容滚动。 */
    private fun drawReturnButton(canvas: Canvas) {
        val text = context.getString(R.string.lyric_return_current)
        val rect = returnButtonRect()
        val radius = dp(OVERLAY_CORNER_DP)
        overlayBgPaint.color = overlayColor(
            com.google.android.material.R.attr.colorPrimaryContainer, settings.highlightColor
        )
        canvas.drawRoundRect(rect, radius, radius, overlayBgPaint)
        drawOverlayText(canvas, text, rect)
    }

    /** 提示条：与「回到当前」同外观；浏览态整块上移避让，无歌词时居中显示。 */
    private fun drawNotice(canvas: Canvas, notice: LyricNotice) {
        val rect = noticeRect()
        if (rect.width() <= 0f) return
        val radius = dp(OVERLAY_CORNER_DP)
        overlayBgPaint.color = overlayColor(
            com.google.android.material.R.attr.colorPrimaryContainer, settings.highlightColor
        )
        canvas.drawRoundRect(rect, radius, radius, overlayBgPaint)
        drawOverlayText(canvas, notice.text, rect)
    }

    private fun drawOverlayText(canvas: Canvas, text: String, rect: RectF) {
        overlayTextPaint.textSize = sp(OVERLAY_TEXT_SP)
        overlayTextPaint.color = overlayColor(
            com.google.android.material.R.attr.colorOnPrimaryContainer, Color.WHITE
        )
        overlayTextPaint.textAlign = Paint.Align.CENTER
        val available = rect.width() - 2 * dp(OVERLAY_TEXT_PADDING_DP)
        val fitted = fitText(text, available)
        val baseline = rect.centerY() - (overlayTextPaint.descent() + overlayTextPaint.ascent()) / 2f
        canvas.drawText(fitted, rect.centerX(), baseline, overlayTextPaint)
    }

    /** 底部「回到当前」的矩形（命中测试与绘制共用同一个函数，两处不会错位）。 */
    private fun returnButtonRect(): RectF {
        val text = context.getString(R.string.lyric_return_current)
        val h = dp(OVERLAY_HEIGHT_DP)
        val w = capsuleWidth(text)
        val bottom = height - paddingBottom - dp(OVERLAY_MARGIN_DP)
        val left = (width - w) / 2f
        return RectF(left, bottom - h, left + w, bottom)
    }

    /**
     * 提示条矩形。
     *
     * 有词时贴底（落在按行渐隐的 6% 区，不遮当前句）；浏览态再上移一格避让「回到当前」；
     * 无词时居中 —— 那时整块歌词区都是空的，居中才看得见。
     */
    private fun noticeRect(): RectF {
        val current = notice ?: return RectF()
        val h = dp(OVERLAY_HEIGHT_DP)
        val margin = dp(OVERLAY_MARGIN_DP)
        val w = capsuleWidth(current.text).coerceAtMost((width - 2 * margin).coerceAtLeast(1f))
        val left = (width - w) / 2f
        if (lines.isEmpty()) {
            val top = (height - h) / 2f
            return RectF(left, top, left + w, top + h)
        }
        val lift = if (mode == Mode.BROWSING) dp(OVERLAY_STACK_LIFT_DP) else 0f
        val bottom = height - paddingBottom - margin - lift
        return RectF(left, bottom - h, left + w, bottom)
    }

    /** 胶囊宽度：文字宽 + 两侧内边距，但不小于最小宽度。 */
    private fun capsuleWidth(text: String): Float {
        overlayMeasurePaint.textSize = sp(OVERLAY_TEXT_SP)
        val textWidth = overlayMeasurePaint.measureText(text)
        return max(dp(RETURN_MIN_WIDTH_DP), textWidth + 2 * dp(OVERLAY_TEXT_PADDING_DP))
    }

    /** 放不下就省略号收尾，绝不让文字画出胶囊外面。 */
    private fun fitText(text: String, maxWidth: Float): String {
        if (maxWidth <= 0f) return text
        overlayMeasurePaint.textSize = sp(OVERLAY_TEXT_SP)
        if (overlayMeasurePaint.measureText(text) <= maxWidth) return text
        return runCatching {
            TextUtils.ellipsize(
                text, TextPaint(overlayMeasurePaint), maxWidth, TextUtils.TruncateAt.END
            ).toString()
        }.getOrDefault(text)
    }

    /** 取主题色；拿不到（主题没定义该 token）时回落到给定值，绝不让自绘崩掉。 */
    private fun overlayColor(attr: Int, fallback: Int): Int =
        runCatching { MaterialColors.getColor(this, attr) }.getOrDefault(fallback)

    /**
     * 按行渐隐：行中心与视图中心的距离决定透明度（5.5.0 取代上下遮罩）。
     *
     * - 距中心 ≤ `height/2 × 0.42` 的行完全不透明（视口中间的 84% 是阅读区）；
     * - 之外线性衰减，最边缘降到 6%（16/255），刚好够看见"还有下一行"但不抢焦点；
     * - 关闭渐隐（[fadeEnabled] = false）时恒为 255，与改造前副屏的表现逐像素一致。
     */
    private fun lineAlpha(lineCenterY: Float): Int {
        if (!fadeEnabled || height <= 0) return 255
        val half = height / 2f
        val solidBand = half * FADE_SOLID_RATIO
        val distance = abs(lineCenterY - half)
        if (distance <= solidBand) return 255
        val span = (half - solidBand).coerceAtLeast(1f)
        val t = ((distance - solidBand) / span).coerceIn(0f, 1f)
        val alpha = (255f + (FADE_MIN_ALPHA - 255f) * t).toInt()
        return alpha.coerceIn(FADE_MIN_ALPHA, 255)
    }

    private fun findIndex(positionMs: Long): Int {
        var index = 0
        for (i in lines.indices) {
            if (positionMs >= lines[i].startTimeMs) index = i else break
        }
        return index
    }

    private companion object {
        /**
         * 单行字号的「字形占位」倍率（字体度量用，不是排版行距）。
         *
         * 本类的全部排版规格都在这里与 [LyricRenderer.Style] 里，**不放布局文件**：
         * 歌词是 Canvas 自绘的，没有逐行 View（8Hz 进度回调下逐行 View 会带来
         * GC 抖动与每帧 requestLayout）。`design/05 §9.2` 给的四个数落在：
         *  - 行距 `1.72`      → `SettingsRepository.playerLyricLineSpacing`
         *  - 当前行 `1.55`    → `SettingsRepository.currentLineScale`
         *  - 基准字号         → `SettingsRepository.playerFontSizeSp`
         *  - 渐隐区 `上下各 58%` → [FADE_SOLID_RATIO] / [FADE_MIN_ALPHA]（5.5.0 改为按行透明度）
         *
         * 6.0 起**没有全屏歌词态**（歌词永远是横屏右栏 / 竖屏 deck 第 3 页），
         * 所以「全屏字号放大 1.35 倍」那条常量与本类的 `sizeScale` 一起删除：
         * 字号只由用户的「歌词设置」决定，不再有第二种来源。
         */
        const val ROW_RATIO = 1.35f

        /**
         * 译注行（译文 / 注音）相对正文的**字号**比例。
         *
         * 0.62 是「一眼看出是附属信息、但又不用凑近看」的折中：再小（0.5 以下）在车机
         * 1080p 屏上会糊，再大（0.75 以上）就和正文抢焦点，与「原文是主角」的排版意图冲突。
         */
        const val SUB_TEXT_RATIO = 0.62f

        /** 译注行的行距倍率：附属信息不需要正文那么松，0.62 × 1.25 ≈ 0.78 倍正文字号。 */
        const val SUB_ROW_RATIO = 1.25f

        /** 译注行最多折几行：再多就不像「一行译注」了，宁可截断。 */
        const val SUB_MAX_ROWS = 2

        /** 译注行的透明度相对正文的折扣，让它在视觉上退后一层。 */
        const val SUB_ALPHA_RATIO = 0.78f

        /** 视口中心 ±(height/2 × 0.42) 的行完全不透明，也就是中间 84% 是阅读区。 */
        const val FADE_SOLID_RATIO = 0.42f

        /** 最边缘的行保留 6% 透明度：看得见"还有下一行"，但不抢当前行的注意力。 */
        const val FADE_MIN_ALPHA = 16

        /** 长按门槛 700ms（车上颠一下不该弹「重新搜索歌词」）。 */
        const val LONG_PRESS_MS = 700L

        /** 超过这个时长还按着就按「拖」处理，不当作点行。 */
        const val TAP_MAX_MS = 350L

        /** 点行后的确认高亮时长。 */
        const val HIGHLIGHT_MS = 300L

        /** 纵向位移超过 8dp 且纵向占优才进入浏览态（与长按的位移门槛同一个值）。 */
        const val DRAG_SLOP_DP = 8f

        /** 松手吸附的缓动时长：要短（车机上等不起），也不要瞬跳。 */
        const val SNAP_MS = 180L

        /** 自绘胶囊的高度（= 最小可点高度 48dp）。 */
        const val OVERLAY_HEIGHT_DP = 48f

        const val OVERLAY_CORNER_DP = 24f

        /** 距屏幕底部与左右两侧的最小留白。 */
        const val OVERLAY_MARGIN_DP = 16f

        /** 「回到当前」的最小宽度。 */
        const val RETURN_MIN_WIDTH_DP = 132f

        const val OVERLAY_TEXT_SP = 15f

        /** 文字与胶囊左右边缘之间的留白。 */
        const val OVERLAY_TEXT_PADDING_DP = 20f

        /** 浏览态下提示条要再上移这么多，避让「回到当前」（48 + 8）。 */
        const val OVERLAY_STACK_LIFT_DP = 56f
    }
}

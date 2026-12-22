package com.suisheng.player.ui

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import androidx.core.view.isVisible
import com.suisheng.player.R
import com.suisheng.player.databinding.ItemSongMatchCandidateBinding
import com.suisheng.player.databinding.PanelSongMatchBinding
import com.suisheng.player.model.LyricMatchPhase
import com.suisheng.player.util.TimeFormat
import kotlin.math.abs

/**
 * 「歌词与匹配」面板（6.2）：顶栏右侧调节图标的二级目录，一屏看到当前歌词、候选与全部调整入口。
 *
 * ## 它只负责「画」，不负责「取」
 *
 * 面板是**纯渲染器**：候选、当前歌词、忙碌态全部由播放页从
 * [com.suisheng.player.playback.PlaybackStateHolder.lyricMatchStatus] 拼成 [State] 传进来，
 * 用户动作全部经 [Callbacks] 回给播放页，再由播放页发给服务。
 * 面板自己不联网、不读盘、不改状态 —— 服务才是唯一的状态持有者。
 *
 * ## 为什么一次点击就应用
 *
 * 车上伸手点一下已经很费劲：选中 → 再点「确认」是两步。「换一版」既是按钮也是整行
 * 的点击动作（[Row] 一次点击即 [Callbacks.onApply]），点完按钮变「正在换…」，
 * 结果由服务的 [com.suisheng.player.model.LyricMatchResult] 回来再复位。
 *
 * ## 平台名从哪来
 *
 * [Row.providerLabel] 是**已经本地化好**的字符串（播放页经 `LyricProviderCatalog`
 * 的 `labelRes` 翻出来）。面板里不出现任何渠道 id / 平台字面量 —— 以后加渠道，
 * 这里零改动。
 */
class SongMatchPanel private constructor(
    private val dialog: Dialog,
    private val binding: PanelSongMatchBinding,
) {

    /** 候选行要显示的全部内容（已不含任何内部词）。 */
    data class Row(
        val index: Int,
        val title: String,
        val artist: String,
        /** 候选自报时长（秒）；0 = 该渠道没给时长。 */
        val durationSec: Int,
        /** 与本地曲目的时长差（秒）；本地时长未知时为 null。 */
        val durationDiffSec: Int?,
        /** 已本地化的平台名（来自渠道注册表的 labelRes）。 */
        val providerLabel: String,
        /** `null` = 还没探测（显示「正在确认…」）；`true` = 有词有时间轴；`false` = 没时间轴。 */
        val hasTimeline: Boolean?,
        /** `false` = 这一版取不到歌词（与「有词但没时间轴」分开说，别把断网说成没歌词）。 */
        val hasLyric: Boolean? = null,
        val hasCover: Boolean,
        /** 达到自动采用口径（打「推荐」角标）。 */
        val recommended: Boolean,
    )

    /** 面板一帧的全部输入。 */
    data class State(
        val songTitle: String,
        val songArtist: String,
        val phase: LyricMatchPhase,
        /** 已本地化的「当前歌词：晴天 · 平台名」；null 时显示 `song_match_current_none`。 */
        val currentLabel: String?,
        val rows: List<Row>,
        /** 点了「换一版」的那一行：按钮变「正在换…」，其余行禁用。 */
        val busyRowIndex: Int? = null,
        val instrumental: Boolean = false,
        val onlineLyricsEnabled: Boolean = true,
    )

    /** 用户动作（全部由播放页转成服务指令 / 打开对应面板）。 */
    data class Callbacks(
        /** 「换一版」：参数是候选行下标（= [Row.index]）。 */
        val onApply: (Int) -> Unit,
        /** 「重新自动匹配」：清掉人工/纯音乐记录并重新跑自动流。 */
        val onRematch: () -> Unit,
        /** 「搜别的版本」：播放页会先收起本面板，再弹既有的搜索对话框。 */
        val onSearchOther: () -> Unit,
        /** 「歌词时间与显示…」：播放页收起本面板后打开歌词调节面板。 */
        val onAdjust: () -> Unit,
        val onToggleInstrumental: () -> Unit,
    )

    private var callbacks: Callbacks? = null

    /** 最近一帧的状态（点击回调里要用，所以必须留一份）。 */
    private var state: State? = null

    /**
     * 面板还在屏幕上吗。
     *
     * 用户点空白 / 按返回键就能把它关掉（`Dialog` 自己 dismiss），那时播放页还握着这个
     * 对象 —— 用它判一下，避免继续往一个已经消失的对话框里画、也避免为它发无用的探测。
     */
    val isShowing: Boolean
        get() = runCatching { dialog.isShowing }.getOrDefault(false)

    /**
     * 重绘整张面板。
     *
     * 每次都整棵重建候选行（≤3 行，成本可以忽略）：行数会随搜索变化，
     * 做「按位置复用」反而要处理增删，收益为零。
     */
    fun update(state: State) {
        this.state = state
        val ctx = binding.root.context

        binding.matchCurrent.text = state.currentLabel
            ?: ctx.getString(R.string.song_match_current_none)

        // 联网歌词总开关关着 ⇒ 搜/重新匹配点了也白点（服务会直接回 ONLINE_DISABLED）
        val enabledAlpha = if (state.onlineLyricsEnabled) 1f else 0.45f
        binding.matchSearchOther.isEnabled = state.onlineLyricsEnabled
        binding.matchSearchOther.alpha = enabledAlpha
        binding.matchRematch.isEnabled = state.onlineLyricsEnabled
        binding.matchRematch.alpha = enabledAlpha

        binding.matchSearchOther.setOnClickListener {
            if (this.state?.onlineLyricsEnabled != true) return@setOnClickListener
            callbacks?.onSearchOther?.invoke()
        }
        binding.matchRematch.setOnClickListener {
            if (this.state?.onlineLyricsEnabled != true) return@setOnClickListener
            callbacks?.onRematch?.invoke()
        }
        binding.matchAdjust.setOnClickListener { callbacks?.onAdjust?.invoke() }

        binding.matchHint.text = hintText(ctx, state)

        renderRows(ctx, state)

        binding.matchInstrumental.setText(
            if (state.instrumental) R.string.song_match_instrumental_unmark
            else R.string.song_match_instrumental_mark
        )
        binding.matchInstrumental.setOnClickListener { callbacks?.onToggleInstrumental?.invoke() }
        binding.matchClose.setOnClickListener { dismiss() }
    }

    fun dismiss() {
        runCatching { dialog.dismiss() }
    }

    // ---------------------------------------------------------------- 内部渲染

    /** 顶部那行说明：正在找 / 没找到 / 默认（点「换一版」）。 */
    private fun hintText(ctx: Context, state: State): String = when {
        state.phase == LyricMatchPhase.SEARCHING -> ctx.getString(R.string.song_match_hint_searching)
        state.rows.isEmpty() -> ctx.getString(R.string.song_match_hint_empty)
        else -> ctx.getString(R.string.song_match_hint_pick)
    }

    private fun renderRows(ctx: Context, state: State) {
        binding.matchRows.removeAllViews()
        val inflater = LayoutInflater.from(ctx)
        state.rows.take(MAX_ROWS).forEach { row ->
            val item = ItemSongMatchCandidateBinding.inflate(inflater, binding.matchRows, false)
            item.candidateTitle.text = row.title
            item.candidateRecommended.isVisible = row.recommended
            item.candidateMeta.text = buildMeta(ctx, row)
            item.candidateFlags.text = buildFlags(ctx, row)

            val busy = state.busyRowIndex == row.index
            // 有一行在换的时候，其它行一律不可点：并发两次「换一版」只会白等一次 BUSY
            item.candidateApply.isEnabled = state.busyRowIndex == null
            item.candidateApply.setText(
                if (busy) R.string.song_match_row_applying else R.string.song_match_row_apply
            )
            val apply = View.OnClickListener {
                // 忙碌态以**当前**这一帧为准（闭包里的 state 可能是上一帧的）
                if (this.state?.busyRowIndex != null) return@OnClickListener
                callbacks?.onApply?.invoke(row.index)
            }
            item.candidateApply.setOnClickListener(apply)
            // 整行同动作：按钮只有 96dp 宽，车机上点行比点按钮容易得多
            item.root.setOnClickListener(apply)
            binding.matchRows.addView(item.root)
        }
    }

    /** 「歌手 · 4:29 · 差 23 秒 · 平台名」—— 空字段直接不占位。 */
    private fun buildMeta(ctx: Context, row: Row): String {
        val parts = ArrayList<String>(4)
        if (row.artist.isNotBlank()) parts.add(row.artist)
        if (row.durationSec > 0) parts.add(TimeFormat.mmss(row.durationSec * 1000L))
        parts.add(durationLabel(ctx, row.durationDiffSec))
        if (row.providerLabel.isNotBlank()) parts.add(row.providerLabel)
        return parts.joinToString(" · ")
    }

    private fun durationLabel(ctx: Context, diffSec: Int?): String = when {
        diffSec == null -> ctx.getString(R.string.song_match_meta_no_duration)
        diffSec == 0 -> ctx.getString(R.string.song_match_meta_same)
        else -> ctx.getString(R.string.song_match_meta_diff, abs(diffSec))
    }

    /**
     * 能力标记：「有歌词 · 有封面」/「无时间轴 · 有封面」/「无歌词 · 无封面」/「正在确认…」。
     *
     * 三档而不是两档：搜索接口只说「有这条记录」，不保证真能取到词。
     * 探测还没回来时宁可显示「正在确认…」，也不要先给一个会变的结论。
     */
    private fun buildFlags(ctx: Context, row: Row): String {
        if (row.hasTimeline == null) return ctx.getString(R.string.song_match_flag_checking)
        val lyric = when {
            row.hasLyric == false -> ctx.getString(R.string.song_match_flag_no_lyric)
            row.hasTimeline -> ctx.getString(R.string.song_match_flag_lyric)
            else -> ctx.getString(R.string.song_match_flag_plain)
        }
        val cover = ctx.getString(
            if (row.hasCover) R.string.song_match_flag_cover else R.string.song_match_flag_no_cover
        )
        return lyric + " · " + cover
    }

    companion object {
        /** 一屏最多 3 条（与取词层的 `MAX_CANDIDATES` 对齐）。 */
        private const val MAX_ROWS = 3

        /**
         * 弹面板。`scrollable = true` 兜小屏 + 大字体：三条候选 + 头部在车机上刚好，
         * 但用户把系统字号调到最大时仍可能超屏高。
         */
        fun show(context: Context, state: State, callbacks: Callbacks): SongMatchPanel {
            val binding = PanelSongMatchBinding.inflate(LayoutInflater.from(context))
            val dialog = PanelHost.build(context, binding.root, scrollable = true)
            return SongMatchPanel(dialog, binding).also {
                it.callbacks = callbacks
                it.update(state)
                it.dialog.show()
            }
        }
    }
}

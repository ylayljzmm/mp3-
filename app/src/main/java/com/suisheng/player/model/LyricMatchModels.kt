package com.suisheng.player.model

/**
 * 每首歌「歌词怎么来的」记录。
 *
 * 三个值覆盖全部真实情况：
 * - [AUTO]：没人工干预过，联网取词可以自动采用（不达标就只提示候选）；
 * - [CONFIRMED]：用户自己点了「用这一版」，之后不再自动换；
 * - [INSTRUMENTAL]：用户标了「这是纯音乐」，之后不再自动搜词。
 *
 * 纯 Kotlin、零 Android 依赖：数据层负责落盘，播放状态层负责广播，UI 层只读。
 */
enum class MatchMode { AUTO, CONFIRMED, INSTRUMENTAL }

/**
 * 一首歌的匹配记录。
 *
 * **不含任何凭据**（不存账号、不存 Cookie、不存接口地址）：这里只记「用户选了哪一版」，
 * 联网取词本身仍然按全局渠道配置走。
 */
data class SongMatchState(
    val mode: MatchMode = MatchMode.AUTO,
    /** [MatchMode.CONFIRMED]：用户选中的渠道 id（展示时只经渠道注册表翻成平台名）。 */
    val providerId: String? = null,
    /** [MatchMode.CONFIRMED]：用户看到的候选歌名（面板「当前歌词：…」那一行）。 */
    val trackTitle: String? = null,
    val trackArtist: String? = null,
    /** 换歌词时是否连封面一起换了（只用于记录，不参与任何判断）。 */
    val coverReplaced: Boolean = false,
    val updatedAtMs: Long = 0L,
    /** 上一次「搜了但没有候选」的时刻；24h 退避的判据。 */
    val lastNoCandidateAtMs: Long = 0L,
) {
    /**
     * 是否还在 24h 退避里。
     *
     * 只对 [MatchMode.AUTO] 生效：用户自己点面板里的「搜别的版本」不受限，
     * 手动标过纯音乐 / 手动选过某一版的歌更不该被「上次没搜到」挡住。
     * `nowMs < lastNoCandidateAtMs` 是时钟回拨，按「不在退避」处理 ——
     * 宁可多搜一次，也不要因为系统时间被改过就永久搜不到词。
     */
    fun isAutoBackoff(nowMs: Long): Boolean =
        mode == MatchMode.AUTO &&
            lastNoCandidateAtMs > 0L &&
            nowMs >= lastNoCandidateAtMs &&
            nowMs - lastNoCandidateAtMs < AUTO_BACKOFF_MS

    companion object {
        /** 无候选后 24h 内不再自动重试。 */
        const val AUTO_BACKOFF_MS = 24L * 60 * 60 * 1000
    }
}

/** 当前曲目的匹配阶段（广播给播放页决定提示条与面板长什么样）。 */
enum class LyricMatchPhase {
    /** 还没有结论（本地已有歌词、或刚切歌）。 */
    NONE,

    /** 正在联网搜候选。 */
    SEARCHING,

    /** 搜到了候选，但没一条够格自动采用 —— 等用户点一下。 */
    NEEDS_CONFIRM,

    /** 没搜到候选（含 24h 退避期内不再重试）。 */
    NO_CANDIDATE,

    /** 用户标了「这是纯音乐」。 */
    INSTRUMENTAL,

    /** 用户已选定某一版。 */
    CONFIRMED,

    /** 联网歌词总开关关着 / 渠道全关。 */
    DISABLED,
}

/**
 * 候选行要显示的全部内容（已不含任何内部词）。
 *
 * [hasTimeline] 三态：`null` = 还没探测（面板显示「正在确认…」）；`true` = 有词有时间轴；
 * `false` = 没取到词或只有纯文本。为什么不是布尔：搜索接口本身不保证歌词可得，
 * 先显示「正在确认…」比先给一个会变的结论更诚实。
 */
data class LyricCandidateSummary(
    val index: Int,
    val providerId: String,
    val title: String,
    val artist: String,
    /** 候选自报时长（秒）；0 = 该渠道没给时长。 */
    val durationSec: Int,
    val hasCover: Boolean,
    val hasTimeline: Boolean? = null,
    /**
     * 这一版到底能不能取到歌词：`null` = 还没探测 / 探测时断网，`true` = 取到了，
     * `false` = 这个渠道说没有这首的词。
     *
     * 与 [hasTimeline] 分开存是为了把「没取到词」和「取到词但没有时间轴」说成两句话
     * （面板行内文案「无歌词」/「无时间轴」）—— 把一次断网说成「这一版没有歌词」，
     * 用户就再也不会去点它了。
     */
    val hasLyric: Boolean? = null,
    /** 是否达到自动采用门槛（面板打「推荐」角标）。 */
    val recommended: Boolean = false,
)

/** 当前曲目的匹配状态（持久状态，监听者接入时补发一次）。 */
data class LyricMatchStatus(
    val songPath: String? = null,
    val phase: LyricMatchPhase = LyricMatchPhase.NONE,
    val candidateCount: Int = 0,
    val candidates: List<LyricCandidateSummary> = emptyList(),
    /** [LyricMatchPhase.CONFIRMED]：用户选中的渠道 id。 */
    val currentProviderId: String? = null,
    val currentTitle: String? = null,
    /** 正在为候选补齐「有没有时间轴」。 */
    val probing: Boolean = false,
)

/**
 * 应用歌词的结果枚举（唯一定义处，纯 Kotlin）。
 *
 * 为什么要枚举而不是 Boolean：用户点「用这一版」之后必须说清「为什么没换成」，
 * 只回成功/失败会把「断网」「这一版没有时间轴」「联网歌词关着」全压成同一句话。
 */
enum class LyricApplyOutcome {
    /** 换上了。 */
    APPLIED,

    /** 已经是这一版了（重复点同一行）。 */
    UNCHANGED,

    /** 取到了词但没有时间轴，不换。 */
    NO_TIMELINE,

    /** 这一版取不到歌词。 */
    NO_LYRIC,

    /** 网络不通 / 下载中断。 */
    NETWORK_FAILED,

    /** 联网歌词开关关着（或渠道全关）。 */
    ONLINE_DISABLED,

    /** 写不进歌词文件。 */
    IO_FAILED,

    /** 服务侧已有一版在换，本次没执行。 */
    BUSY,

    /** 当前没有在播的歌。 */
    NO_SONG,

    /** 候选集已经因为切歌 / 重新搜索而失效。 */
    NO_CANDIDATE,

    /** 下载期间切了歌，结果丢弃。 */
    CANCELLED,

    /**
     * 这一版需要会员才能取到歌词。
     *
     * 6.0 的五个渠道都不会产生它；先落位枚举与文案，6.1 接平台账号时不用再改一次 UI。
     */
    NEEDS_MEMBERSHIP,
}

/** 一次「用这一版」的结果（一次性事件，不补发）。 */
data class LyricMatchResult(
    val outcome: LyricApplyOutcome,
    val candidateIndex: Int = -1,
    /** 换上的候选歌名（提示语用）。 */
    val title: String? = null,
    val providerId: String? = null,
    val coverReplaced: Boolean = false,
)

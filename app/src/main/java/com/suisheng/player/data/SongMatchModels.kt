package com.suisheng.player.data

import com.suisheng.player.lrc.LyricDocument
import com.suisheng.player.model.LyricApplyOutcome

/**
 * 一条候选的「取词」结果。
 *
 * 三态而不是「文档或 null」：用户点「用这一版」失败时，界面必须能分清
 * 「网络不通（可以再试）」与「这一版就是没有歌词（换一版吧）」，否则只能给一句
 * 含糊的「失败」，用户不知道该重试还是该换。
 */
sealed interface CandidateFetch {

    /** 拿到了歌词文档。[timed] = 是否带真实时间轴（纯文本渠道为 false）。 */
    data class Doc(val document: LyricDocument, val timed: Boolean) : CandidateFetch

    /** 接口正常，但没有歌词。 */
    data object NoLyric : CandidateFetch

    /** 网络 / 解析失败（可重试，因此不会被缓存）。 */
    data object Failed : CandidateFetch
}

/**
 * 一条候选：展示字段 + 取词闭包。
 *
 * [fetch] 是闭包而不是 id：搜索阶段只发搜索请求，真正的歌词请求要等「探测」或
 * 「用这一版」才发生；闭包内含去重 memo，同一候选最多一次真实请求（失败不缓存，允许重试）。
 *
 * [coverUrl] 为 `null` 表示这一版没有封面 —— 面板如实显示「无封面」，不假装有。
 * [durationSec] 为 0 表示该渠道没给时长（此时时长项不参与打分，也不参与自动采用判断）。
 */
data class LyricCandidate(
    val providerId: String,
    val title: String,
    val artist: String,
    val durationSec: Int,
    val coverUrl: String?,
    val score: Int,
    val fetch: () -> CandidateFetch,
)

/** 自动匹配的结果（切歌首载那一条链的返回值）。 */
sealed interface AutoMatchResult {

    /** 过门槛并已落盘。 */
    data class Adopted(val load: SongMetadataLoader.LyricLoadResult, val candidate: LyricCandidate) :
        AutoMatchResult

    /** 有候选但一条都没过门槛 —— **一个字都没写**，只把候选交给面板。 */
    data class NeedConfirm(val candidates: List<LyricCandidate>) : AutoMatchResult

    /** 一条候选都没有（已记 24h 退避）。 */
    data object NoCandidate : AutoMatchResult

    /** 24h 内不再自动请求。 */
    data object Backoff : AutoMatchResult

    /** 用户已标记「这是纯音乐」。 */
    data object Instrumental : AutoMatchResult

    /** 联网歌词总开关关着 / 渠道全关。 */
    data object OnlineDisabled : AutoMatchResult
}

/**
 * 一次「用这一版」在数据层的结果。
 *
 * [coverPath] 只在真的换了封面时非空（[coverReplaced] = true）：
 * 换歌词成功但这一版没封面时，原封面必须原样保留，调用方不能拿 null 去刷黑胶。
 */
data class LyricApplyResult(
    val outcome: LyricApplyOutcome,
    val document: LyricDocument? = null,
    val lrcPath: String? = null,
    val coverPath: String? = null,
    val coverReplaced: Boolean = false,
)

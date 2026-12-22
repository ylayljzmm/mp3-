package com.suisheng.player.data

/**
 * 一次匹配请求的「本地这一侧」：用户想听的是什么。
 *
 * [durationMs] 未知传 0（此时时长项不参与任何判断）。
 */
data class MatchQuery(
    val title: String,
    val artist: String,
    val durationMs: Long,
)

/** 一条候选自报的元数据（[durationSec] = 0 表示该渠道没给时长）。 */
data class MatchMeta(
    val title: String,
    val artist: String,
    val durationSec: Int,
)

/**
 * 歌曲匹配的**纯规则**：相似度刻度、打分公式、自动采用门槛。
 *
 * 抽出来的唯一理由是可测：这套规则算错时的表现是「车上某一首歌换成了错词」，
 * 只有把纯逻辑摆在这里、用单测钉住边界，才敢改阈值。
 *
 * 打分与相似度刻度与 5.10.0 的联网取词器**完全一致**（常量、正则、公式逐字保留）：
 * 取词器的候选排序与这里的自动采用门槛必须同源，否则会出现「排序第一的那条不达标、
 * 排序第三的反而自动采用」这种自相矛盾的行为。
 */
object SongMatchPolicy {

    /** 入围门槛：相似度 ≥3 才算「标题像」，低于它一律不当候选。 */
    const val TITLE_MATCH_MIN = 3

    /** 「标题很像」：完全相同 10 / 包含 7。自动采用必须达到这一档。 */
    const val TITLE_STRONG = 7

    /** 歌手对得上（沿用相似度刻度：完全相同 10 / 包含 7）。 */
    const val ARTIST_STRONG = 7

    /** 自动采用允许的时长差上限（秒）。 */
    const val DURATION_AUTO_MAX_DIFF_SEC = 5L

    /**
     * 候选自报时长缺失时是否阻断自动采用。
     *
     * 默认阻断 = 「拿不准就问你一句」。五个渠道里有一个不给时长，此时无法用时差区分
     * 原唱与翻唱，宁可让用户点一下「用这一版」，也不要偷偷换一版可能错的词。
     * 留成单点开关是为了上线后按反馈放宽时只改一行。
     */
    const val DURATION_UNKNOWN_BLOCKS_AUTO = true

    /** 归一化标题：去大小写、去括号/方括号里的版本后缀、去空白与常见标点。 */
    fun normalizeTitle(value: String): String = value.lowercase()
        .replace(Regex("\\(.*?\\)"), "")
        .replace(Regex("\\[.*?\\]"), "")
        .replace(Regex("[\\s\\-_'’·:：]"), "")
        .trim()

    /**
     * 标题相似度刻度：完全相同 10 / 一方包含另一方 7 / 前 4 个字相同 3 / 其它 0。
     *
     * 用「包含」而不是编辑距离，是因为搜索结果里的标题普遍带着 `- Live`、`（电视剧主题曲）`
     * 这类后缀，归一化之后「晴天」与「晴天娃娃」之间就是一个包含关系。
     */
    fun similarity(a: String, b: String): Int {
        val left = normalizeTitle(a)
        val right = normalizeTitle(b)
        if (left.isEmpty() || right.isEmpty()) return 0
        if (left == right) return 10
        if (left.contains(right) || right.contains(left)) return 7
        return if (left.take(4) == right.take(4)) 3 else 0
    }

    private val IGNORED_ARTISTS = setOf("未知歌手", "本地音乐", "<unknown>", "Unknown")

    /** 这个歌手名值不值得参与打分/搜索：占位名与空串一律不算。 */
    fun isUsefulArtist(artist: String): Boolean = artist.isNotBlank() && artist !in IGNORED_ARTISTS

    /**
     * 「同一首歌的**另一种东西**」的标题特征（伴奏 / live / 翻唱 / remix…）。
     *
     * 命中就扣 25 分（差不多等于「标题完全对不上」的量级），但**不直接排除** ——
     * 有些冷门歌真的只有伴奏版有词，扣分之后如果它是唯一候选仍然会被采用。
     */
    private val SUSPICIOUS_TITLE = Regex(
        "(伴奏|ktv|karaoke|remix|dj|女声版|男声版|童声|翻唱|原唱\\s*[:：]|钢琴版|吉他版|纯音乐" +
            "|instrumental|cover|live|现场|片段|铃声|加速|降速|8bit|抖音|混音|串烧|教学|前奏|升调|降调)",
        RegexOption.IGNORE_CASE,
    )

    /** 标题里命中的变体标记（已小写）。 */
    fun variantMarkers(value: String): Set<String> =
        SUSPICIOUS_TITLE.findAll(value).map { it.value.lowercase() }.toSet()

    /**
     * 候选标题里有没有**用户这首歌本来没有**的变体标记。
     *
     * 直接比「命中就扣分」会误伤一类常见情况：用户存的文件本来就是官方 Live 版
     * （`晴天 (Live)`），此时所有候选都带 `live`，一起扣分等于没扣，反而让
     * 「(KTV版伴奏)」这种真正的错配跟它对分。所以先各自取出命中的标记词，
     * 只有候选**多出来**的那部分才算可疑。
     */
    fun hasUnexpectedVariantMarker(candidateTitle: String, requestTitle: String): Boolean {
        val wanted = variantMarkers(requestTitle)
        return variantMarkers(candidateTitle).any { it !in wanted }
    }

    /** 标题硬门槛：只有歌手对上、歌名完全不像的候选一律不要。 */
    fun titleMatches(title: String, candidateTitle: String): Boolean =
        similarity(title, candidateTitle) >= TITLE_MATCH_MIN

    /**
     * 候选打分（排序用）。
     *
     * ```
     * 标题相似度 * 10 + 歌手相似度 * 6
     *   + 时长差 ≤3s → +8，≤10s → +4，>30s → -20
     *   - 命中「伴奏/翻唱/DJ/live…」→ -25
     * ```
     *
     * 时长这一项很关键：它能把「同一首歌的另一种编曲/现场版」和「真正这个伴奏」分开，
     * 也是目前唯一能在标题完全同名时区分翻唱的信号。调用方没有时长时（0）这一项不参与打分。
     */
    fun score(query: MatchQuery, candidate: MatchMeta): Int {
        var score = similarity(query.title, candidate.title) * 10
        if (isUsefulArtist(query.artist)) {
            score += similarity(query.artist, candidate.artist) * 6
        }
        if (query.durationMs > 0L && candidate.durationSec > 0) {
            val diff = kotlin.math.abs(query.durationMs / 1000L - candidate.durationSec.toLong())
            score += when {
                diff <= 3L -> 8
                diff <= 10L -> 4
                diff > 30L -> -20
                else -> 0
            }
        }
        if (hasUnexpectedVariantMarker(candidate.title, query.title)) score -= 25
        return score
    }

    /**
     * 6.2 自动采用口径（取代 [meetsAutoAdopt] 作为自动流的上车判断）。
     *
     * 自动流改为「默认用最优，但绝不拿明显错的版本」：标题必须像（≥3），且不带用户原曲
     * 没有的变体词（伴奏 / DJ / 翻唱 / Live …）。歌手、时长只参与 [score] 排序，
     * 不再因为歌手写法差异（如「周杰伦 / Jay Chou」）或缺时长把一首能用的候选挡在门外。
     */
    fun isAutoPreferred(query: MatchQuery, candidateTitle: String): Boolean =
        titleMatches(query.title, candidateTitle) &&
            !hasUnexpectedVariantMarker(candidateTitle, query.title)

    /**
     * 自动流按分数顺序逐个试词时，可以尝试的候选下标。
     *
     * - 先只用标题像的；
     * - 其中只要有一条不带多余变体词，就只在这些干净的版本里挑（杜绝自动上伴奏/DJ 版）；
     * - **全部候选都带多余变体词时返回空**：宁可不显示歌词，也不自动换错版。
     */
    fun autoAdoptableIndices(query: MatchQuery, candidateTitles: List<String>): List<Int> =
        candidateTitles.indices.filter { isAutoPreferred(query, candidateTitles[it]) }

    /**
     * 自动采用门槛：四项全满足才允许「一个字都不问就换词」。
     *
     * ① 标题像（≥3）且很像（≥7）；② 本地有歌手名时歌手也得对得上；
     * ③ 候选没有多出来的变体词；④ 本地有时长时，候选时长要么已知且差 ≤5s，
     * 要么受 [DURATION_UNKNOWN_BLOCKS_AUTO] 控制。
     */
    fun meetsAutoAdopt(query: MatchQuery, candidate: MatchMeta): Boolean {
        if (!titleMatches(query.title, candidate.title)) return false
        if (similarity(query.title, candidate.title) < TITLE_STRONG) return false
        if (isUsefulArtist(query.artist) && similarity(query.artist, candidate.artist) < ARTIST_STRONG) {
            return false
        }
        if (hasUnexpectedVariantMarker(candidate.title, query.title)) return false
        val localMs = query.durationMs
        if (localMs > 0L) {
            val candSec = candidate.durationSec
            if (candSec <= 0) return !DURATION_UNKNOWN_BLOCKS_AUTO
            if (kotlin.math.abs(localMs / 1000L - candSec.toLong()) > DURATION_AUTO_MAX_DIFF_SEC) {
                return false
            }
        }
        return true
    }
}

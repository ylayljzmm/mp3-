package com.suisheng.player.data

import com.suisheng.player.lrc.LrcParser
import com.suisheng.player.lrc.LyricDocument
import com.suisheng.player.lrc.LyricProviderConfig
import com.suisheng.player.lrc.LyricProviders
import com.suisheng.player.lrc.YrcParser
import com.suisheng.player.model.LrcLine
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 一次联网取词的结果：文档 + 哪个渠道给的（UI 显示来源、「换一个渠道」也靠它）。 */
data class LyricFetchOutcome(
    val document: LyricDocument,
    val providerId: String,
)

/**
 * 联网歌词取词器。
 *
 * ## 渠道是注册表驱动的
 *
 * 旧实现把 4 个渠道硬编码成一个 `listOf({...})`，用户无法关掉某个源、也无法调整尝试顺序，
 * 遇到某个源抽风时只能整个关掉联网歌词。现在渠道 id、顺序、开关都由
 * [LyricProviderConfig] 决定，这里只负责「按配置依次试」。
 *
 * ## 两层：先搜索，再取词
 *
 * 6.0 起把原来的「搜索 + 逐个取词」拆成两段，因为用户要**先看到候选再决定**：
 *
 * - [searchCandidates] 只发搜索请求，返回 ≤[MAX_CANDIDATES] 条候选（每条带一个取词闭包），
 *   **不下载任何歌词**；
 * - 闭包里的取词在「探测有没有时间轴」或「用这一版」时才发生，同一个候选最多一次真实请求
 *   （失败不缓存，允许重试）。
 *
 * 旧的 [fetch] 原样保留（签名与行为都不变，手动「重新搜歌词」那条链还在用它），
 * 它内部走 [fetchFrom] —— 那个函数现在是「逐候选取词，第一个有轴歌词赢」的兼容层。
 *
 * ## 有轴优先于无轴
 *
 * 纯文本结果（例如某个渠道对英文歌只回纯文本）只能给占位时间轴。如果它直接返回，后面渠道的
 * 好时间轴就永远用不上。所以每一轮查询里先收集「无轴」结果当兜底，本轮内找到有轴的就
 * 直接返回 —— 最多多花一轮查询，不会全量重试。
 *
 * ## 一个渠道不是只问一个候选
 *
 * 五个源里没有一个能靠「搜索第一条」就稳定拿到对的歌：前排常年被翻唱占满，
 * 有的源会把「(Live)」指到综艺翻唱，有的源会给「(蒙面唱将猜猜猜)」。所以每个源都是：
 *
 * 1. 把搜索结果当作**候选集**，用 [SongMatchPolicy.score] 打分（标题/歌手相似度 + 时长贴合度 -
 *    「伴奏/翻唱/DJ/remix/live…」惩罚）；
 * 2. **标题必须真的像**（[SongMatchPolicy.titleMatches]，相似度 ≥ 3）才算候选 ——
 *    只有歌手对上而歌名不像的条目一律丢弃，宁可漏也不要错；
 * 3. 按分数取前 [MAX_CANDIDATES] 个。
 *
 * 时长这一项很关键：它能把「同一首歌的另一种编曲/现场版」和「真正这个伴奏」分开，
 * 也是目前唯一能在标题完全同名时区分翻唱的信号。调用方没有时长时（0）这一项不参与打分。
 *
 * ## 译文轨不再被当成正文
 *
 * 旧实现把译文轨作为 `plain` 参数交给 `fromPlainText()`，于是「译文」被当成「正文」
 * 并且被塞了一条 5 秒一行的假时间轴 —— 表现为歌词能显示、但和歌完全对不上。
 * 现在译文走 [LrcParser.mergeTranslation]，按时间戳挂到原文行上，对不上的行留空。
 *
 * ## 打分/相似度只有一份实现
 *
 * 相似度刻度、打分公式、变体词判断都在 [SongMatchPolicy]（纯 Kotlin、可单测）。
 * 本类只保留同名的一行转发，避免「取词排序」与「自动采用门槛」两处口径分叉。
 */
class OnlineLyricFetcher {

    fun fetch(
        title: String,
        artist: String,
        config: LyricProviderConfig = LyricProviderConfig(),
        onlyProviderId: String? = null,
        /** 是否优先请求逐字轨（目前只有一个渠道支持）。关掉可省一次大字段的传输。 */
        preferWordLevel: Boolean = true,
        /** 这首歌的时长（毫秒）。用来给候选打分、把翻唱/串烧排到后面；未知传 0。 */
        durationMs: Long = 0L,
    ): LyricFetchOutcome? {
        val providerIds = onlyProviderId
            ?.takeIf { LyricProviders.isKnown(it) }
            ?.let { listOf(it) }
            ?: config.enabledOrder()
        if (providerIds.isEmpty()) return null

        for ((track, singer) in buildSearchQueries(title, artist)) {
            // 注意 `track`/`singer` 只用来拼搜索词；给候选打分、以及识别头部伪行时，
            // 一律用**用户原本的歌名与歌手**。否则回退轮（比如丢掉歌手只搜歌名）会因为
            // 歌手项为空而让翻唱与原唱同分，等于把打分这一层白送掉。
            val request = SearchRequest(
                queryTitle = track,
                queryArtist = singer,
                title = title,
                artist = artist,
                durationMs = durationMs,
            )
            var weak: LyricFetchOutcome? = null
            for (id in providerIds) {
                val result = runCatching {
                    fetchFrom(id, request, preferWordLevel)
                }.getOrNull() ?: continue
                if (result.document.lines.isEmpty()) continue
                val outcome = LyricFetchOutcome(result.document, id)
                if (result.timed) return outcome
                if (weak == null) weak = outcome
            }
            // 这一轮所有渠道都只给了无轴文本：有词总比没词强，收下它，不再换查询词重试。
            if (weak != null) return weak
        }
        return null
    }

    /**
     * 只做「搜索 → 过滤 → 打分排序 → 取前 3」，**不取歌词**。
     *
     * 返回数量 ≤ [MAX_CANDIDATES]，已按 score 降序（并列保持渠道配置顺序 = 稳定排序）。
     * 查询词策略：先试 `rounds[0]`（歌名+歌手）；只有整轮 0 候选才试下一轮（最多 2 轮，防请求放大）。
     *
     * [onlyProviderId] 给「用户指定过渠道」的场景用（与 [fetch] 同语义：先试它，取不到再兜底，
     * 兜底由调用方再发一次 `onlyProviderId = null` 完成）。
     */
    fun searchCandidates(
        title: String,
        artist: String,
        durationMs: Long = 0L,
        config: LyricProviderConfig = LyricProviderConfig(),
        onlyProviderId: String? = null,
        preferWordLevel: Boolean = true,
    ): List<LyricCandidate> = run {
        val providerIds = onlyProviderId
            ?.takeIf { LyricProviders.isKnown(it) }
            ?.let { listOf(it) }
            ?: config.enabledOrder()
        if (providerIds.isEmpty()) return@run emptyList()
        val query = MatchQuery(title, artist, durationMs)
        for ((track, singer) in buildSearchQueries(title, artist).take(MAX_SEARCH_ROUNDS)) {
            val request = SearchRequest(
                queryTitle = track,
                queryArtist = singer,
                title = title,
                artist = artist,
                durationMs = durationMs,
            )
            val merged = ArrayList<LyricCandidate>()
            for (id in providerIds) {
                val items = runCatching { searchFrom(id, request, preferWordLevel) }.getOrNull().orEmpty()
                items.forEach { c ->
                    merged += LyricCandidate(
                        providerId = id,
                        title = c.title,
                        artist = c.artist,
                        durationSec = c.durationSec,
                        coverUrl = c.coverUrl,
                        score = SongMatchPolicy.score(query, MatchMeta(c.title, c.artist, c.durationSec)),
                        fetch = memoize(c.fetch),
                    )
                }
            }
            if (merged.isNotEmpty()) {
                return@run merged.sortedByDescending { it.score }.take(MAX_CANDIDATES)
            }
        }
        emptyList()
    }

    // ---------------------------------------------------------------- 渠道分发

    /** 一次取词请求：搜索用 [queryTitle]/[queryArtist]，打分用 [title]/[artist]。 */
    private data class SearchRequest(
        val queryTitle: String,
        val queryArtist: String,
        val title: String,
        val artist: String,
        val durationMs: Long,
    )

    /** 单次渠道结果。[timed] = 是否带真实时间轴（纯文本渠道为 false）。 */
    private data class ProviderResult(val document: LyricDocument, val timed: Boolean)

    /** 一条候选（搜索阶段的产物）：展示字段 + 取词闭包。 */
    private data class ProviderCandidate(
        val title: String,
        val artist: String,
        val durationSec: Int,
        val coverUrl: String?,
        val fetch: () -> CandidateFetch,
    )

    /** 渠道分发：搜索阶段（只发搜索请求）。 */
    private fun searchFrom(
        id: String,
        request: SearchRequest,
        preferWordLevel: Boolean,
    ): List<ProviderCandidate> = when (id) {
        LyricProviders.NETEASE -> searchNetease(request, preferWordLevel)
        LyricProviders.KUGOU -> searchKugou(request)
        LyricProviders.QQ -> searchQqMusic(request)
        LyricProviders.MIGU -> searchMigu(request)
        LyricProviders.LRCLIB -> searchLrcLib(request)
        else -> emptyList()
    }

    /**
     * 旧 [fetch] 的兼容层：逐候选取词，第一个有轴歌词的赢；全都没有轴时返回第一个无轴的
     * （与 5.10.0 的行为逐条等价，见各渠道的取词闭包）。
     */
    private fun fetchFrom(
        id: String,
        request: SearchRequest,
        preferWordLevel: Boolean,
    ): ProviderResult? {
        var weak: ProviderResult? = null
        for (c in runCatching { searchFrom(id, request, preferWordLevel) }.getOrNull().orEmpty()) {
            val r = c.fetch() as? CandidateFetch.Doc ?: continue
            if (r.document.lines.isEmpty()) continue
            if (r.timed) return ProviderResult(r.document, true)
            if (weak == null) weak = ProviderResult(r.document, false)
        }
        return weak
    }

    /** 探测与「用这一版」共用一次结果；[CandidateFetch.Failed] 不缓存，允许用户重试。 */
    private fun memoize(raw: () -> CandidateFetch): () -> CandidateFetch {
        val cache = java.util.concurrent.atomic.AtomicReference<CandidateFetch?>(null)
        return {
            cache.get() ?: raw().also { if (it !is CandidateFetch.Failed) cache.set(it) }
        }
    }

    // ---------------------------------------------------------------- 网易云

    /**
     * 网易云：搜索用 `cloudsearch/pc`，不是 `search/get/web`。
     *
     * `search/get/web` 在高 limit 下会莫名其妙返回空 `songs`（同一个查询换 `limit=12`
     * 又正常），换 `cloudsearch/pc` 之后稳定返回，且 limit 拉到 30 能把官方原唱条目也捞进来。
     * 官方条目是否出现在前 30 条很关键：只取「第一条」时永远拿到翻唱。
     */
    private fun searchNetease(request: SearchRequest, preferWordLevel: Boolean): List<ProviderCandidate> {
        val keyword = buildKeyword(request.queryTitle, request.queryArtist)
        val searchUrl =
            "https://music.163.com/api/cloudsearch/pc?s=${encode(keyword)}&type=1&offset=0&limit=30"
        val headers = neteaseHeaders()
        val searchJson = httpGetText(searchUrl, headers)?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return emptyList()
        val songs = searchJson.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        if (songs.length() == 0) return emptyList()

        val items = (0 until songs.length()).mapNotNull { songs.optJSONObject(it) }
        val metaOf: (JSONObject) -> CandidateMeta = { song ->
            CandidateMeta(
                title = song.optString("name"),
                artist = neteaseArtistOf(song),
                // cloudsearch/pc 的 dt 是毫秒；老的 artists 结构里叫 duration。
                durationSec = ((song.optLong("dt").takeIf { it > 0L }
                    ?: song.optLong("duration")) / 1000L).toInt(),
            )
        }
        val ranked = rankCandidates(request, items, metaOf)

        return ranked.mapNotNull { song ->
            val id = song.optLong("id")
            if (id <= 0L) return@mapNotNull null
            val meta = metaOf(song)
            ProviderCandidate(
                title = meta.title,
                artist = meta.artist,
                durationSec = meta.durationSec,
                coverUrl = song.optJSONObject("al")?.optString("picUrl")?.takeIf { it.startsWith("http") },
                fetch = {
                    try {
                        val document = fetchNeteaseLyric(id, request, preferWordLevel, headers)
                        if (document == null || document.lines.isEmpty()) {
                            CandidateFetch.NoLyric
                        } else {
                            CandidateFetch.Doc(document, timed = true)
                        }
                    } catch (_: Exception) {
                        CandidateFetch.Failed
                    }
                },
            )
        }
    }

    private fun fetchNeteaseLyric(
        id: Long,
        request: SearchRequest,
        preferWordLevel: Boolean,
        headers: Map<String, String>,
    ): LyricDocument? {
        // lv=1 原文轨，tv=-1 译文轨，rv=-1 罗马音（注音）轨，yv=-1 逐字轨。
        // yv 不加时接口不会返回 `yrc` 字段，逐字就永远拿不到 —— 这是旧实现漏掉的一处。
        val lyricUrl = "https://music.163.com/api/song/lyric?id=$id&lv=1&kv=1&tv=-1&rv=-1&yv=-1"
        // 这里用「失败就抛」的取法：取词闭包要能把「断网」与「这一版没词」分开报给用户。
        val body = httpGetTextOrThrow(lyricUrl, headers)
        val lyricJson = runCatching { JSONObject(body) }.getOrNull() ?: return null

        val translation = lyricJson.optJSONObject("tlyric")?.optString("lyric")
        val phonetic = lyricJson.optJSONObject("romalrc")?.optString("lyric")

        // 行级轨先单独建好并挂上侧轨：`tlyric` / `romalrc` 的时间轴是跟着 `lrc` 生成的，
        // 与逐字 `yrc` 不是同一套基准（实测侧轨对 lrc 命中 42/45、对 yrc 命中 0/45）。
        // 所以侧轨一律先挂在行级轨上，需要逐字时再整行搬运过去 —— 顺序反了就会成片丢译文。
        val synced = lyricJson.optJSONObject("lrc")?.optString("lyric")?.takeIf { it.isNotBlank() }
        val lineDoc = synced
            ?.takeUnless { looksLikeAudiobook(it) }
            ?.let { LrcParser.parseDocument(stripCreditHeader(it, request.title, request.artist)) }
            ?.takeIf { it.lines.isNotEmpty() }
            ?.copy(sourceProviderId = LyricProviders.NETEASE)
            ?.let { LrcParser.mergePhonetic(LrcParser.mergeTranslation(it, translation), phonetic) }

        // 逐字轨优先：yrc 带每一行、每个字的起止毫秒，是「KTV 字字对应」的唯一真数据源。
        // 它不保证每首歌都有，也不保证格式规整，所以任何一步不像 yrc 就静默回落到行级轨。
        if (preferWordLevel) {
            val yrc = lyricJson.optJSONObject("yrc")?.optString("lyric").orEmpty()
            if (YrcParser.looksLikeYrc(yrc)) {
                val wordLines = runCatching { YrcParser.parse(yrc) }.getOrDefault(emptyList())
                // yrc 里同样带着「作词 : 林夕」这类制作信息行，只是它们也带逐字标签，
                // 所以要在**解析成行之后**再滤一次。
                val cleaned = stripCreditLines(wordLines, request.title, request.artist)
                if (cleaned.isNotEmpty()) {
                    val wordDoc = LyricDocument.singleTrack(cleaned)
                        .copy(sourceProviderId = LyricProviders.NETEASE)
                    // 有行级轨就按行对应关系把译文/注音搬过来，没有就原样返回逐字轨。
                    return lineDoc?.let { LrcParser.retargetSideTracks(wordDoc, it) } ?: wordDoc
                }
            }
        }

        return lineDoc
    }

    private fun neteaseArtistOf(song: JSONObject): String {
        val array = song.optJSONArray("ar") ?: song.optJSONArray("artists") ?: return ""
        return (0 until array.length()).joinToString("/") { index ->
            array.optJSONObject(index)?.optString("name").orEmpty()
        }
    }

    // ---------------------------------------------------------------- 酷狗

    /**
     * 酷狗：`songsearch.kugou.com` → `lyrics.kugou.com` 两步。
     *
     * 旧实现走 `mobilecdn.kugou.com/api/v3/search/song`，这个域名现在的证书是
     * `*.cdn.myqcloud.com` 的，`HttpURLConnection` 直接 `SSLHandshakeException` ——
     * 也就是**旧渠道在真机上从来没成功过**。`songsearch.kugou.com` 的证书是对的。
     *
     * 歌词只取 `fmt=lrc`。`fmt=krc` 返回的 base64 解出来不是标准 KRC（XOR 之后是
     * `k2$P` 开头的私有容器，第二段密钥未知），所以逐字轨这条路走不通，不碰。
     */
    private fun searchKugou(request: SearchRequest): List<ProviderCandidate> {
        val keyword = buildKeyword(request.queryTitle, request.queryArtist)
        val searchUrl = "https://songsearch.kugou.com/song_search_v2?keyword=${encode(keyword)}" +
            "&page=1&pagesize=15&userid=-1&clientver=&platform=WebFilter" +
            "&filter=2&iscorrection=1&privilege_filter=0"
        val searchJson = httpGetText(searchUrl)?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return emptyList()
        val lists = searchJson.optJSONObject("data")?.optJSONArray("lists") ?: return emptyList()
        if (lists.length() == 0) return emptyList()

        val items = (0 until lists.length()).mapNotNull { lists.optJSONObject(it) }
        val metaOf: (JSONObject) -> CandidateMeta = { item ->
            CandidateMeta(
                title = item.optString("SongName"),
                artist = item.optString("SingerName"),
                durationSec = item.optInt("Duration", 0),
            )
        }
        val ranked = rankCandidates(request, items, metaOf)

        return ranked.mapNotNull { item ->
            val hash = item.optString("FileHash").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val albumAudioId = item.optLong("Audioid")
            val meta = metaOf(item)
            ProviderCandidate(
                title = meta.title,
                artist = meta.artist,
                durationSec = meta.durationSec,
                coverUrl = item.optString("Image").takeIf { it.startsWith("http") },
                fetch = {
                    try {
                        val lyric = fetchKugouLyric(hash, albumAudioId, request, meta.durationSec)
                        if (lyric == null || lyric.lines.isEmpty()) {
                            CandidateFetch.NoLyric
                        } else {
                            CandidateFetch.Doc(lyric, timed = true)
                        }
                    } catch (_: Exception) {
                        CandidateFetch.Failed
                    }
                },
            )
        }
    }

    private fun fetchKugouLyric(
        hash: String,
        albumAudioId: Long,
        request: SearchRequest,
        durationSec: Int,
    ): LyricDocument? {
        val searchLyricUrl = buildString {
            append("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc")
            append("&hash=").append(hash)
            append("&album_audio_id=").append(albumAudioId)
            append("&keyword=").append(encode(request.title))
            if (durationSec > 0) append("&duration=").append(durationSec * 1000)
        }
        val lyricSearchBody = httpGetTextOrThrow(searchLyricUrl)
        val lyricSearch = runCatching { JSONObject(lyricSearchBody) }.getOrNull() ?: return null
        val candidate = lyricSearch.optJSONArray("candidates")?.optJSONObject(0) ?: return null
        val lyricId = candidate.optString("id")
        val accessKey = candidate.optString("accesskey")
        if (lyricId.isBlank() || accessKey.isBlank()) return null

        val downloadUrl = "https://lyrics.kugou.com/download?ver=1&client=pc" +
            "&id=$lyricId&accesskey=$accessKey&fmt=lrc&charset=utf8"
        val downloadBody = httpGetTextOrThrow(downloadUrl)
        val downloadJson = runCatching { JSONObject(downloadBody) }.getOrNull() ?: return null
        val content = downloadJson.optString("content").takeIf { it.isNotBlank() } ?: return null
        val decoded = runCatching {
            String(android.util.Base64.decode(content, android.util.Base64.DEFAULT), Charsets.UTF_8)
        }.getOrDefault(content).removePrefix("\uFEFF")
        // 这个渠道踩过最难看的一个坑：搜《成都》/赵雷，标题歌手时长全对，
        // 返回的却是「本字幕由TME AI技术生成」的有声书字幕。只能看正文。
        if (looksLikeAudiobook(decoded)) return null
        val document = LrcParser.parseDocument(
            stripCreditHeader(decoded, request.title, request.artist),
        )
        if (document.lines.isEmpty()) return null
        return document.copy(sourceProviderId = LyricProviders.KUGOU)
    }

    // ---------------------------------------------------------------- QQ 音乐

    /**
     * QQ 音乐：`search_for_qq_cp` → `fcg_query_lyric_new.fcg`。
     *
     * 旧的 `client_search_cp` 现在恒返回空列表（接口下架了），`search_for_qq_cp` 仍然可用。
     *
     * `trans` 字段实测 18 首歌**全部为空串**，所以这里虽然还调 `mergeTranslation`（留着
     * 无害，万一哪天恢复了直接生效），但渠道能力表里不再宣称有译文。
     */
    private fun searchQqMusic(request: SearchRequest): List<ProviderCandidate> {
        val keyword = buildKeyword(request.queryTitle, request.queryArtist)
        val searchUrl = "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp?format=json&p=1&n=15" +
            "&w=${encode(keyword)}&aggr=1&lossless=0&cr=1&new_json=1&platform=yqq.json"
        val headers = mapOf("Referer" to "https://y.qq.com/")
        val searchJson = httpGetText(searchUrl, headers)?.let { parseJsonBody(it) } ?: return emptyList()
        val songs = searchJson.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list")
            ?: return emptyList()
        if (songs.length() == 0) return emptyList()

        val items = (0 until songs.length()).mapNotNull { songs.optJSONObject(it) }
        val metaOf: (JSONObject) -> CandidateMeta = { song ->
            CandidateMeta(
                title = song.optString("songname"),
                artist = qqSingerOf(song),
                durationSec = song.optInt("interval", 0),
            )
        }
        val ranked = rankCandidates(request, items, metaOf)

        return ranked.mapNotNull { song ->
            val songId = song.optLong("songid").takeIf { it > 0L } ?: song.optLong("id")
            if (songId <= 0L) return@mapNotNull null
            val meta = metaOf(song)
            ProviderCandidate(
                title = meta.title,
                artist = meta.artist,
                durationSec = meta.durationSec,
                coverUrl = qqAlbumCoverUrl(song),
                fetch = {
                    try {
                        val lyric = fetchQqLyric(songId, request, headers)
                        if (lyric == null || lyric.lines.isEmpty()) {
                            CandidateFetch.NoLyric
                        } else {
                            CandidateFetch.Doc(lyric, timed = true)
                        }
                    } catch (_: Exception) {
                        CandidateFetch.Failed
                    }
                },
            )
        }
    }

    /** 专辑封面：`new_json=1` 时 mid 在 `album.mid`，老结构在顶层 `albummid`。 */
    private fun qqAlbumCoverUrl(song: JSONObject): String? {
        val mid = song.optJSONObject("album")?.optString("mid")?.takeIf { it.isNotBlank() }
            ?: song.optString("albummid").takeIf { it.isNotBlank() }
            ?: return null
        return "https://y.gtimg.cn/music/photo_new/T002R300x300M000$mid.jpg"
    }

    private fun fetchQqLyric(
        songId: Long,
        request: SearchRequest,
        headers: Map<String, String>,
    ): LyricDocument? {
        val lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
            "?format=json&nobase64=1&songtype=0&musicid=$songId"
        val lyricBody = httpGetTextOrThrow(lyricUrl, headers)
        val lyricJson = parseJsonBody(lyricBody) ?: return null
        // 歌词正文里常把换行、冒号写成 `&#10;` / `&#58;` 这样的数字实体，
        // 不解码就会得到一条根本解析不出时间戳的单行。
        val lyricText = unescapeNumericEntities(lyricJson.optString("lyric"))
            .takeIf { it.isNotBlank() } ?: return null
        if (looksLikeAudiobook(lyricText)) return null
        val base = LrcParser.parseDocument(
            stripCreditHeader(lyricText, request.title, request.artist),
        )
        if (base.lines.isEmpty()) return null
        val trans = unescapeNumericEntities(lyricJson.optString("trans")).takeIf { it.isNotBlank() }
        return LrcParser.mergeTranslation(base.copy(sourceProviderId = LyricProviders.QQ), trans)
    }

    /** `new_json=1` 时 `singer` 是对象数组，老接口是字符串化的数组，两种都认。 */
    private fun qqSingerOf(song: JSONObject): String {
        val array = song.optJSONArray("singer")
        if (array != null) {
            return (0 until array.length()).joinToString("/") { index ->
                array.optJSONObject(index)?.optString("name").orEmpty()
            }
        }
        val raw = song.optString("singer")
        if (raw.isBlank()) return ""
        return runCatching {
            JSONArray(raw).let { arr ->
                (0 until arr.length()).joinToString("/") { index ->
                    arr.optJSONObject(index)?.optString("name").orEmpty()
                }
            }
        }.getOrDefault(raw)
    }

    // ---------------------------------------------------------------- 咪咕音乐

    /**
     * 咪咕：`search_all.do` 的结果里**直接带歌词地址**，GET 就是 LRC 文本。
     *
     * 这是目前唯一一个「不用二次查询、一次搜索就把歌词 URL 拿到手」的源，代价是：
     *
     * - 结果是二维数组（`songResultData.resultList`），要先拍平；
     * - **没有时长字段**，所以时长打分对它不生效，只能靠标题+歌手
     *   （自动采用也会因此被「候选无时长」这一条挡住，交由用户点一下）；
     * - LRC 开头有 5~15 行伪造的「歌曲信息」行，不清掉就会当成歌词一句句唱出来；
     * - 英文歌常常只回纯文本，这种只能当无轴兜底。
     *
     * `trcUrl` 是**带时间轴的中文译词**（英文歌 95~127 行完整对齐），走 mergeTranslation。
     */
    private fun searchMigu(request: SearchRequest): List<ProviderCandidate> {
        val keyword = buildKeyword(request.queryTitle, request.queryArtist)
        val searchUrl = "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/content/search_all.do" +
            "?isCopyrightQuery=&pageNo=1&pageSize=20&searchSwitch=%7B%22song%22%3A1%7D" +
            "&text=${encode(keyword)}&sort=0&gender=0&tariff=0&star=0" +
            "&appId=1&isCorrect=1&isSuggestion=0"
        val headers = mapOf("Referer" to "https://music.migu.cn/")
        val searchJson = httpGetText(searchUrl, headers)?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return emptyList()

        val raw = searchJson.optJSONObject("songResultData")?.optJSONArray("resultList") ?: return emptyList()
        val flat = ArrayList<JSONObject>()
        for (i in 0 until raw.length()) {
            val row = raw.optJSONObject(i)
            if (row != null) {
                flat.add(row)
            } else {
                // 二维数组：[ [song, song], [song] ] 这种形状要拍平
                val nested = raw.optJSONArray(i) ?: continue
                for (j in 0 until nested.length()) {
                    nested.optJSONObject(j)?.let { flat.add(it) }
                }
            }
        }
        if (flat.isEmpty()) return emptyList()

        val metaOf: (JSONObject) -> CandidateMeta = { item ->
            CandidateMeta(
                title = item.optString("name"),
                artist = miguSingersOf(item),
                // 结果里没有时长字段，时长项自然不参与打分。
                durationSec = 0,
            )
        }
        val ranked = rankCandidates(request, flat, metaOf)

        return ranked.mapNotNull { item ->
            val lyricUrl = item.optString("lyricUrl").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val trcUrl = item.optString("trcUrl").takeIf { it.isNotBlank() }
            val meta = metaOf(item)
            ProviderCandidate(
                title = meta.title,
                artist = meta.artist,
                durationSec = 0,
                coverUrl = miguCoverUrl(item),
                fetch = {
                    try {
                        val fetched = fetchMiguLyric(lyricUrl, trcUrl, request)
                        if (fetched == null) {
                            CandidateFetch.NoLyric
                        } else {
                            CandidateFetch.Doc(fetched.first, timed = fetched.second)
                        }
                    } catch (_: Exception) {
                        CandidateFetch.Failed
                    }
                },
            )
        }
    }

    /** 封面字段：几个图片位按顺序取第一个能用的。 */
    private fun miguCoverUrl(item: JSONObject): String? {
        for (name in MIGU_COVER_FIELDS) {
            val url = item.optString(name)
            if (url.startsWith("http")) return url
        }
        return null
    }

    /**
     * 咪咕取词：返回 `(文档, 是否有时间轴)`；取不到返回 null。
     *
     * 只有正文、解析不出时间轴时返回无轴文档（`timed = false`）—— 调用方据此把它当兜底候选，
     * 而不是当成「这一版没有歌词」。
     */
    private fun fetchMiguLyric(
        lyricUrl: String,
        trcUrl: String?,
        request: SearchRequest,
    ): Pair<LyricDocument, Boolean>? {
        val body = httpGetTextOrThrow(lyricUrl)
        if (looksLikeAudiobook(body)) return null
        // 识别头部伪行用**用户原本的歌名歌手**：搜索结果里的 `name` 可能带
        // 「(蒙面唱将猜猜猜)」这种后缀，拿它去匹配就对不上了。
        val cleaned = stripCreditHeader(body, request.title, request.artist)
        if (cleaned.isBlank()) return null

        val document = LrcParser.parseDocument(cleaned)
        if (document.lines.isEmpty()) {
            val plain = LrcParser.fromPlainText(cleaned)
            if (plain.isEmpty()) return null
            return LyricDocument.singleTrack(plain).copy(sourceProviderId = LyricProviders.MIGU) to false
        }

        // 译词取不到不算失败：正文已经拿到了，缺译文只是少一层附属信息。
        val translation = trcUrl
            ?.let { url -> httpGetText(url) }
            ?.let { stripCreditHeader(it, request.title, request.artist) }
        val base = document.copy(sourceProviderId = LyricProviders.MIGU)
        return LrcParser.mergeTranslation(base, translation) to true
    }

    /** `singers` 是对象数组；有些版本给的是字符串数组，两种都认。 */
    private fun miguSingersOf(item: JSONObject): String {
        val array = item.optJSONArray("singers") ?: return ""
        val names = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i)
            if (obj != null) {
                names.add(obj.optString("name"))
            } else {
                names.add(array.optString(i))
            }
        }
        return names.filter { it.isNotBlank() }.joinToString("/")
    }

    /**
     * 清掉 LRC 开头的「制作信息」伪行和段落标记。
     *
     * 这些行**每个源都有**，不只是咪咕 —— 实测某些源的首行就是
     * `作词 : 林夕` / `歌名 - 歌手` / `词：林夕`。它们带真实时间戳，所以会被当成
     * 第一句歌词唱出来，用户看到的就是「歌词第一句是作词是谁」。
     *
     * 只在前 [HEAD_WINDOW_MS] 毫秒（无轴时是前 [HEAD_WINDOW_LINES] 行）内动手，
     * 因为正常歌词里也可能出现「旁白：……」这种带冒号的句子，不能全文扫。
     * 另外还清掉 `[verse]` / `[chorus]` 这类段落标记。
     */
    private fun stripCreditHeader(text: String, title: String, artist: String): String {
        val kept = ArrayList<String>()
        var lineIndex = 0
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd()
            val body = TIMESTAMP_PREFIX.replace(line, "").trim()
            if (body.isEmpty()) {
                kept.add(line)
                continue
            }
            val startMs = TIMESTAMP_PREFIX.find(line)?.let { parseFirstTimestamp(it.value) } ?: -1L
            // 两个窗口取并集：头 15 秒**或者**头 25 行。
            // 只看时间会漏 —— 实测「出品监制」这类行排在文件最前面却带着 20 多秒的时间戳；
            // 只看行号又会误伤带前置间奏的歌。
            val inHead = (startMs >= 0L && startMs <= HEAD_WINDOW_MS) ||
                lineIndex < HEAD_WINDOW_LINES
            lineIndex++
            val drop = body == MIGU_WATERMARK ||
                SECTION_MARKER.matches(body) ||
                (inHead && (META_LABEL.containsMatchIn(body) || isTitleHeader(body, title, artist)))
            if (!drop) kept.add(line)
        }
        val result = kept.joinToString("\n")
        // 保险：万一这首歌的词全是制作信息（理论上不存在），清完就空了，那就别清。
        return if (LrcParser.parseDocument(result).lines.size >= 3) result else text
    }

    private fun isTitleHeader(body: String, title: String, artist: String): Boolean {
        val match = TITLE_HEADER.matchEntire(body) ?: return false
        val left = match.groupValues[1]
        val right = match.groupValues[2]
        return similarity(title, left) >= 7 ||
            similarity(title, right) >= 7 ||
            (isUsefulArtist(artist) && similarity(artist, right) >= 7)
    }

    /**
     * 这段文本其实是**有声书字幕 / AI 生成字幕**，不是歌词。
     *
     * 实测某个源搜《成都》/赵雷，第一条候选（标题、歌手、时长全都对得上）的歌词却是
     * 「本字幕由TME AI技术生成」「欢迎收听由懒人听书出品的玄医枭后」「演播 耳雨」。
     * 这种条目任何标题/歌手/时长打分都拦不住，只能看正文。
     */
    private fun looksLikeAudiobook(text: String): Boolean =
        text.lineSequence().take(AUDIOBOOK_SNIFF_LINES).any { AUDIOBOOK_MARKER.containsMatchIn(it) }

    /**
     * [stripCreditHeader] 的逐字轨版本。
     *
     * yrc 已经解析成 [LrcLine]（每行带着逐字时间标签），没法再按文本行去切，只能按行滤。
     */
    private fun stripCreditLines(lines: List<LrcLine>, title: String, artist: String): List<LrcLine> {
        val kept = lines.filterIndexed { index, line ->
            val body = line.text.trim()
            if (body.isEmpty()) return@filterIndexed true
            // 水印和 `[verse]` / `[MUSIC]` 这类段落标记**在文件任何位置都要删**：
            // 它们不是歌词，而且实测 `[MUSIC]` 可能出现在中间，
            // 留着会把后面的行整体顶偏一位，两侧轨就再也对不齐了。
            if (body == MIGU_WATERMARK || SECTION_MARKER.matches(body)) return@filterIndexed false
            // 与 [stripCreditHeader] 同一套窗口规则：头 15 秒**或者**头 25 行。
            if (line.startTimeMs > HEAD_WINDOW_MS && index >= HEAD_WINDOW_LINES) return@filterIndexed true
            val drop = META_LABEL.containsMatchIn(body) || isTitleHeader(body, title, artist)
            !drop
        }
        return if (kept.size >= 3) kept else lines
    }

    /** 从 `[mm:ss.xx]` / `[mm:ss.xx][mm:ss.yy]…` 里取**第一个**时间标签的毫秒值。 */
    private fun parseFirstTimestamp(tag: String): Long? {
        val inner = tag.substringAfter('[', "").substringBefore(']', "")
        if (inner.isEmpty()) return null
        val parts = inner.split(":")
        if (parts.size != 2) return null
        val minutes = parts[0].toLongOrNull() ?: return null
        val secondsPart = parts[1].replace(',', '.')
        val seconds = secondsPart.substringBefore('.').toLongOrNull() ?: return null
        val fraction = secondsPart.substringAfter('.', "")
        val millis = when (fraction.length) {
            0 -> 0L
            1 -> fraction.toLongOrNull()?.times(100L) ?: 0L
            2 -> fraction.toLongOrNull()?.times(10L) ?: 0L
            else -> fraction.take(3).toLongOrNull() ?: 0L
        }
        return minutes * 60_000L + seconds * 1000L + millis
    }

    // ---------------------------------------------------------------- LRCLIB

    /**
     * LRCLIB：先 `GET /api/get`（精确匹配），404 再 `GET /api/search` 排序取第一条。
     *
     * 中文曲库返回的是**繁体**，而且接口偶尔十几秒不返回（实测遇到过 13814ms 的超时）——
     * 所以超时压到 5 秒，并且排在国产源之后。
     *
     * 两条路都做成候选：`/api/get` 的响应体在这里发一次、被取词闭包缓存，用户点「用这一版」
     * 时不会再发第二次请求。`/api/get` 是精确匹配接口，不做标题过滤（与 5.10.0 一致）。
     */
    private fun searchLrcLib(request: SearchRequest): List<ProviderCandidate> {
        val out = ArrayList<ProviderCandidate>(MAX_CANDIDATES + 1)

        // `/api/get` 用**用户原本的歌名歌手**去问：回退轮里只有歌名的查询词反而会把
        // 艺术家过滤掉，命中率更低。
        val directBody = fetchLrcLibGetBody(request.title, request.artist)
        if (directBody != null) {
            val item = runCatching { JSONObject(directBody) }.getOrNull()
            if (item != null && item.optInt("code", 0) != 404) {
                val synced = item.optString("syncedLyrics")
                val plain = item.optString("plainLyrics")
                if (synced.isNotBlank() || plain.isNotBlank()) {
                    out += ProviderCandidate(
                        title = item.optString("trackName").ifBlank { request.title },
                        artist = item.optString("artistName").ifBlank { request.artist },
                        durationSec = item.optDouble("duration", 0.0).toInt(),
                        coverUrl = null,
                        fetch = {
                            val timedDoc = docFromLrcDocument(synced, LyricProviders.LRCLIB)
                            val doc = timedDoc ?: docFromPlainDocument(plain, LyricProviders.LRCLIB)
                            if (doc == null) {
                                CandidateFetch.NoLyric
                            } else {
                                CandidateFetch.Doc(doc, timed = timedDoc != null)
                            }
                        },
                    )
                }
            }
        }

        val array = searchLrcLibArray(request.title, request.artist)
        if (array != null && array.length() > 0) {
            val items = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            val metaOf: (JSONObject) -> CandidateMeta = { item ->
                CandidateMeta(
                    title = item.optString("trackName", item.optString("name")),
                    artist = item.optString("artistName", item.optString("artist")),
                    durationSec = item.optDouble("duration", 0.0).toInt(),
                )
            }
            val ranked = rankCandidates(request, items, metaOf)
            ranked.forEach { item ->
                // 只认带轴的那一档：与 5.10.0 一致（只有纯文本的条目在搜索阶段就被丢掉）。
                val synced = item.optString("syncedLyrics")
                if (synced.isBlank()) return@forEach
                val meta = metaOf(item)
                out += ProviderCandidate(
                    title = meta.title,
                    artist = meta.artist,
                    durationSec = meta.durationSec,
                    coverUrl = null,
                    fetch = {
                        docFromLrcDocument(synced, LyricProviders.LRCLIB)
                            ?.let { CandidateFetch.Doc(it, timed = true) }
                            ?: CandidateFetch.NoLyric
                    },
                )
            }
        }
        return out
    }

    /** 精确匹配接口的原始响应体（取词闭包要复用它，所以不在这里解析成文档）。 */
    private fun fetchLrcLibGetBody(title: String, artist: String): String? {
        val url = buildString {
            append("https://lrclib.net/api/get?track_name=").append(encode(title))
            if (isUsefulArtist(artist)) {
                append("&artist_name=").append(encode(artist))
            }
        }
        return httpGetText(url, timeoutMs = LRCLIB_TIMEOUT_MS)
    }

    private fun searchLrcLibArray(title: String, artist: String): JSONArray? {
        val url = buildString {
            append("https://lrclib.net/api/search?track_name=").append(encode(title))
            if (isUsefulArtist(artist)) {
                append("&artist_name=").append(encode(artist))
            }
        }
        val body = httpGetText(url, timeoutMs = LRCLIB_TIMEOUT_MS) ?: return null
        return runCatching { JSONArray(body) }.getOrNull()
    }

    // ---------------------------------------------------------------- 候选打分

    private data class CandidateMeta(
        val title: String,
        val artist: String,
        /** 候选自报的时长（秒）；没有就是 0，此时时长项不打分。 */
        val durationSec: Int,
    )

    /**
     * 过滤 + 排序 + 截断。**标题不像的候选直接丢弃**（见 [titleMatches]）。
     * 打分公式见 [SongMatchPolicy.score]。
     */
    private fun <T> rankCandidates(
        request: SearchRequest,
        items: List<T>,
        meta: (T) -> CandidateMeta,
    ): List<T> = items
        .map { it to meta(it) }
        .filter { (_, info) -> titleMatches(request.title, info.title) }
        .sortedByDescending { (_, info) -> scoreCandidate(request, info) }
        .take(MAX_CANDIDATES)
        .map { (item, _) -> item }

    /** 打分只有一份实现（[SongMatchPolicy.score]），这里只做参数搬运。 */
    private fun scoreCandidate(request: SearchRequest, candidate: CandidateMeta): Int =
        SongMatchPolicy.score(
            MatchQuery(request.title, request.artist, request.durationMs),
            MatchMeta(candidate.title, candidate.artist, candidate.durationSec),
        )

    /** 见 [SongMatchPolicy.hasUnexpectedVariantMarker]。 */
    private fun hasUnexpectedVariantMarker(candidateTitle: String, requestTitle: String): Boolean =
        SongMatchPolicy.hasUnexpectedVariantMarker(candidateTitle, requestTitle)

    /** 见 [SongMatchPolicy.variantMarkers]。 */
    private fun variantMarkers(value: String): Set<String> = SongMatchPolicy.variantMarkers(value)

    /** 见 [SongMatchPolicy.titleMatches]。 */
    private fun titleMatches(title: String, candidateTitle: String): Boolean =
        SongMatchPolicy.titleMatches(title, candidateTitle)

    /** 见 [SongMatchPolicy.similarity]。 */
    private fun similarity(a: String, b: String): Int = SongMatchPolicy.similarity(a, b)

    /** 见 [SongMatchPolicy.normalizeTitle]。 */
    private fun normalizeTitle(value: String): String = SongMatchPolicy.normalizeTitle(value)

    /** 见 [SongMatchPolicy.isUsefulArtist]。 */
    private fun isUsefulArtist(artist: String): Boolean = SongMatchPolicy.isUsefulArtist(artist)

    // ---------------------------------------------------------------- 结果包装

    private fun docFromLrcDocument(text: String?, providerId: String): LyricDocument? {
        if (text.isNullOrBlank()) return null
        val document = LrcParser.parseDocument(text)
        if (document.lines.isEmpty()) return null
        return document.copy(sourceProviderId = providerId)
    }

    private fun docFromPlainDocument(text: String?, providerId: String): LyricDocument? {
        if (text.isNullOrBlank()) return null
        val lines = LrcParser.fromPlainText(text)
        if (lines.isEmpty()) return null
        return LyricDocument.singleTrack(lines).copy(sourceProviderId = providerId)
    }

    // ---------------------------------------------------------------- 查询词

    /**
     * 「歌名 歌手」拼成搜索词；歌手不可用时只搜歌名。
     *
     * 只有拼搜索词时才允许丢歌手 —— 那是为了让回退轮能搜到「库里歌手名和标签不一致」
     * 的歌。打分永远用用户原本的歌名歌手（见 [SearchRequest]）。
     */
    private fun buildKeyword(title: String, artist: String): String =
        if (isUsefulArtist(artist)) "$title $artist" else title

    private fun buildSearchQueries(title: String, artist: String): List<Pair<String, String>> {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        val validArtist = isUsefulArtist(cleanArtist)
        return listOfNotNull(
            cleanTitle to cleanArtist,
            cleanTitle to "",
            if (validArtist) cleanTitle to cleanArtist.substringBefore(" feat") else null,
            normalizeTitle(cleanTitle) to if (validArtist) cleanArtist else ""
        ).distinct()
    }

    // ---------------------------------------------------------------- 工具

    private fun unescapeNumericEntities(text: String): String {
        if (text.isEmpty() || !text.contains('&')) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '&') {
                val semi = text.indexOf(';', i)
                if (semi in (i + 1)..(i + 9)) {
                    val bodyText = text.substring(i + 1, semi)
                    val code = when {
                        bodyText.startsWith("#x") || bodyText.startsWith("#X") ->
                            bodyText.substring(2).toIntOrNull(16)
                        bodyText.startsWith("#") -> bodyText.substring(1).toIntOrNull()
                        else -> null
                    }
                    if (code != null && code > 0) {
                        sb.append(code.toChar())
                        i = semi + 1
                        continue
                    }
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun parseJsonBody(body: String): JSONObject? {
        val trimmed = body.trim()
        val jsonText = when {
            trimmed.startsWith("{") -> trimmed
            trimmed.contains("(") && trimmed.endsWith(")") ->
                trimmed.substringAfter("(").dropLast(1)
            else -> trimmed
        }
        return runCatching { JSONObject(jsonText) }.getOrNull()
    }

    /**
     * GET 一段文本；失败（非 2xx / 异常）返回 null。
     *
     * 搜索阶段用它：搜索失败就是「这个渠道这次没候选」，不值得往上抛。
     */
    private fun httpGetText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): String? = runCatching { httpGetTextOrThrow(url, headers, timeoutMs) }.getOrNull()

    /**
     * 同 [httpGetText]，但**失败就抛**。
     *
     * 取词阶段用它：候选取词必须能分清「网络不通」和「这一版就是没有歌词」——
     * 前者要告诉用户「可以再试」，后者要告诉用户「换一版吧」。把两者都压成 null，
     * 用户看到的就只剩一句含糊的失败。异常一路抛到取词闭包，那里转成
     * [CandidateFetch.Failed]（不缓存，可重试）；旧 [fetch] 的调用点外面本来就
     * 包着 `runCatching`，行为与「返回 null」逐条一致。
     */
    private fun httpGetTextOrThrow(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            setRequestProperty("User-Agent", BROWSER_UA)
            setRequestProperty("Accept", "application/json, text/plain, */*")
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun neteaseHeaders(): Map<String, String> = mapOf(
        "Referer" to "https://music.163.com/",
        "Origin" to "https://music.163.com"
    )

    private fun encode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 12; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        private const val DEFAULT_TIMEOUT_MS = 8_000

        /** LRCLIB 出过十几秒不返回的记录，单独压短，免得拖垮整轮查询。 */
        private const val LRCLIB_TIMEOUT_MS = 5_000

        /** 每个渠道最多真正取几个候选的歌词；也是候选面板一屏的条数。 */
        private const val MAX_CANDIDATES = 3

        /** 候选搜索最多换几轮查询词（先「歌名 歌手」，再退回「只有歌名」）。 */
        private const val MAX_SEARCH_ROUNDS = 2

        /** 咪咕搜索结果里的封面字段，按优先级取第一个能用的。 */
        private val MIGU_COVER_FIELDS = listOf("img1", "img2", "img3", "imgUrl")

        private val TIMESTAMP_PREFIX = Regex("^\\s*(\\[\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?\\]\\s*)+")

        private val TITLE_HEADER = Regex("^(.{1,40}?)\\s+-\\s+(.{1,40})$")

        private const val MIGU_WATERMARK = "@migu music@"

        /** LRC 头部「作词：xxx」这类伪行的特征：短的标签 + 全角/半角冒号。 */
        private val META_LABEL = Regex("^[^：:]{1,12}[：:]")

        /** 段落标记，如 `[verse]` / `[chorus]` / `[bridge]`。 */
        private val SECTION_MARKER = Regex("^\\[[a-zA-Z _-]{2,20}]$")

        private const val HEAD_WINDOW_MS = 15_000L

        private const val HEAD_WINDOW_LINES = 25

        /**
         * 有声书 / AI 字幕的特征词。
         *
         * 实测某个源搜《成都》/赵雷，标题歌手时长全对，歌词却是「本字幕由TME AI技术生成」
         * 「欢迎收听由懒人听书出品的玄医枭后」—— 只能从正文认出来。
         */
        private val AUDIOBOOK_MARKER = Regex(
            "(本字幕|字幕由|由.{0,12}出品|AI技术生成|AI智能字幕|懒人听书|喜马拉雅" +
                "|欢迎收听|有声书|演播|播讲|朗读|第[0-9一二三四五六七八九十百千]+集)",
            RegexOption.IGNORE_CASE,
        )

        /** 只看开头这么多行判是不是有声书，避免正片歌词里偶然出现「第X集」。 */
        private const val AUDIOBOOK_SNIFF_LINES = 12
    }
}

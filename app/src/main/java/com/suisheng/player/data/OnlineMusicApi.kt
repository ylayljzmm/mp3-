package com.suisheng.player.data

import com.suisheng.player.data.auth.PlatformAccounts
import com.suisheng.player.data.music.KuwoSource
import com.suisheng.player.data.music.MultiSearchResult
import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.data.music.NeteaseSource
import com.suisheng.player.data.music.Net
import com.suisheng.player.data.music.SourceSearchResult
import com.suisheng.player.data.music.SourceUrlResult
import com.suisheng.player.model.OnlinePlaylistSummary
import com.suisheng.player.model.OnlineTrackRef
import com.suisheng.player.model.PlaylistLoadResult
import com.suisheng.player.model.Song
import com.suisheng.player.util.MediaPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 在线音乐的统一入口（6.1 起按音源注册表分发）。
 *
 * ## 三条路
 *
 * - **网易云**：直连（[NeteaseSource]），登录后带 Cookie；离线不再依赖第三方接口基址；
 * - **酷我**：直连（[KuwoSource]），免登录；
 * - **QQ 音乐 / 酷狗 / 咪咕**：走用户配置的接口基址（`types=search&source=` 这一套），
 *   基址不可达时该源记为「失败」，其它源不受影响（失败隔离）。
 *
 * ## 自动换源
 *
 * [resolvePlayUrlForSong]：先按歌曲自带平台取地址；取不到（无版权 / 需会员 / 接口挂了）
 * 就去其它平台搜同一首（标题、歌手、时长按 [com.suisheng.player.data.SongMatchPolicy] 严格核对），
 * 找到能播的就放那一版，并在返回值里标明「换过源」，由播放服务提示用户。
 */
class OnlineMusicApi(
    private val settings: SettingsRepository,
    private val accounts: PlatformAccounts? = null,
) {

    data class PlayUrlResult(val url: String, val bitrate: Int)

    /**
     * 播放地址解析结果（带换源 / 登录失效信息）。
     *
     * [switchedFrom] 非空 = 原平台放不了，已换到 [usedSource] 播放；
     * [accountExpired] 非空 = 解析途中发现该平台登录已失效（已写回 [PlatformAccounts]）。
     */
    data class ResolvedOnlineUrl(
        val url: String,
        val bitrate: Int,
        val usedSource: String,
        val switchedFrom: String? = null,
        val accountExpired: String? = null,
    )

    /**
     * [resolvePlayUrlForSong] 的完整结果：即使一首歌最终放不了（[resolved] 为 null），
     * [accountExpired] 也可能有值 —— 调用方要据此提示「登录已失效」，别把提示吞掉。
     */
    data class OnlineResolveOutcome(
        val resolved: ResolvedOnlineUrl? = null,
        val accountExpired: String? = null,
    )

    // ------------------------------------------------------------------ 搜索

    /** 兼容旧调用：单源（默认网易云）搜索，失败返回空表。 */
    fun searchSongs(keyword: String, page: Int = 1, count: Int = 30, source: String = MusicSources.NETEASE): List<Song> =
        (searchSource(keyword, page, count, source) as? SourceSearchResult.Ok)?.songs.orEmpty()

    fun searchSource(
        keyword: String,
        page: Int = 1,
        count: Int = 30,
        source: String = MusicSources.NETEASE,
    ): SourceSearchResult {
        if (keyword.isBlank()) return SourceSearchResult.Ok(emptyList())
        return when (source) {
            MusicSources.NETEASE ->
                NeteaseSource.search(keyword, page, count, cookie(NeteaseSource.ID))
            MusicSources.KUWO -> KuwoSource.search(keyword, page, count)
            else -> searchViaApiBase(keyword, page, count, source)
        }
    }

    /**
     * 全平台搜索（并发）：各源独立成败，返回按平台分桶的结果与失败列表。
     */
    suspend fun searchAll(keyword: String, count: Int = 20): MultiSearchResult = coroutineScope {
        if (keyword.isBlank()) return@coroutineScope MultiSearchResult(keyword, emptyMap(), emptyList())
        val results = MusicSources.all().map { spec ->
            async(Dispatchers.IO) {
                spec.id to runCatching { searchSource(keyword, 1, count, spec.id) }
                    .getOrDefault(SourceSearchResult.Failed)
            }
        }.awaitAll()
        val perSource = LinkedHashMap<String, List<Song>>()
        val failed = ArrayList<String>()
        for ((id, result) in results) {
            when (result) {
                is SourceSearchResult.Ok -> perSource[id] = result.songs
                SourceSearchResult.Failed -> failed.add(id)
            }
        }
        MultiSearchResult(keyword, perSource, failed)
    }

    fun searchPlaylists(keyword: String, page: Int = 1, count: Int = 20): List<OnlinePlaylistSummary> {
        if (keyword.isBlank()) return emptyList()
        return searchPlaylistsViaCloudSearch(keyword, page, count)
    }

    // ------------------------------------------------------------------ 地址解析

    /** 兼容旧调用：单源解析，失败返回 null。 */
    fun resolvePlayUrl(song: Song): PlayUrlResult? {
        val parts = MediaPath.parseOnline(song.path) ?: return null
        return resolvePlayUrl(parts.source, parts.trackId)
    }

    fun resolvePlayUrl(source: String, trackId: String): PlayUrlResult? {
        val result = resolveFromSource(source, trackId)
        return if (result is SourceUrlResult.Ok) PlayUrlResult(result.url, result.bitrate) else null
    }

    /**
     * 播放服务用的解析入口：原平台放不了就自动换源；登录失效在这里标记。
     *
     * @return [OnlineResolveOutcome.resolved] 为 null 表示所有能试的平台都放不了
     */
    suspend fun resolvePlayUrlForSong(song: Song): OnlineResolveOutcome = withContext(Dispatchers.IO) {
        val parts = MediaPath.parseOnline(song.path) ?: return@withContext OnlineResolveOutcome()
        val primary = resolveFromSource(parts.source, parts.trackId)
        if (primary is SourceUrlResult.Ok) {
            return@withContext OnlineResolveOutcome(
                resolved = ResolvedOnlineUrl(primary.url, primary.bitrate, parts.source)
            )
        }
        // 原平台失败：若它是已登录的网易云，顺手确认登录态（只在这一条失败路径上多一次请求）
        var expired: String? = null
        if (parts.source == MusicSources.NETEASE) {
            val ck = cookie(MusicSources.NETEASE)
            if (ck != null && NeteaseSource.fetchAccount(ck) == null) {
                accounts?.markExpired(MusicSources.NETEASE)
                expired = MusicSources.NETEASE
            }
        }
        val fallback = findByFallback(song, parts.source)
        if (fallback != null) {
            OnlineResolveOutcome(
                resolved = ResolvedOnlineUrl(
                    url = fallback.url,
                    bitrate = fallback.bitrate,
                    usedSource = fallback.source,
                    switchedFrom = parts.source,
                    accountExpired = expired,
                ),
                accountExpired = expired,
            )
        } else {
            OnlineResolveOutcome(resolved = null, accountExpired = expired)
        }
    }

    private fun resolveFromSource(source: String, trackId: String): SourceUrlResult = when (source) {
        MusicSources.NETEASE ->
            NeteaseSource.resolveUrl(trackId, settings.onlineMusicQuality, cookie(NeteaseSource.ID))
        MusicSources.KUWO -> KuwoSource.resolveUrl(trackId)
        else -> resolveViaApiBase(source, trackId)
    }

    private data class FallbackHit(val source: String, val url: String, val bitrate: Int)

    /** 去其它平台找同一首歌；要求歌名、歌手对得上且不是原曲没有的变体版本。 */
    private fun findByFallback(song: Song, excludeSource: String): FallbackHit? {
        val query = listOf(song.title, song.artist)
            .filter { it.isNotBlank() && it != "未知歌手" }
            .joinToString(" ")
        if (query.isBlank()) return null
        val queryMeta = MatchQuery(song.title, song.artist, song.durationMs)
        for (spec in MusicSources.all()) {
            if (spec.id == excludeSource) continue
            val candidates = (searchSource(query, 1, 6, spec.id) as? SourceSearchResult.Ok)?.songs ?: continue
            val best = candidates
                .map { s -> s to MatchMeta(s.title, s.artist, (s.durationMs / 1000L).toInt()) }
                .sortedByDescending { (_, meta) -> SongMatchPolicy.score(queryMeta, meta) }
                .firstOrNull { (_, meta) -> acceptableFallback(queryMeta, meta) }
                ?: continue
            val trackId = MediaPath.parseOnline(best.first.path)?.trackId ?: continue
            val resolved = resolveFromSource(spec.id, trackId)
            if (resolved is SourceUrlResult.Ok) return FallbackHit(spec.id, resolved.url, resolved.bitrate)
        }
        return null
    }

    private fun acceptableFallback(query: MatchQuery, candidate: MatchMeta): Boolean {
        if (!SongMatchPolicy.titleMatches(query.title, candidate.title)) return false
        if (SongMatchPolicy.similarity(query.title, candidate.title) < SongMatchPolicy.TITLE_STRONG) return false
        if (SongMatchPolicy.isUsefulArtist(query.artist) &&
            SongMatchPolicy.similarity(query.artist, candidate.artist) < SongMatchPolicy.ARTIST_STRONG
        ) return false
        if (SongMatchPolicy.hasUnexpectedVariantMarker(candidate.title, query.title)) return false
        // 双方都有时长时要求接近（换源不放错版本）；任一方没有时长时放宽，靠标题 + 歌手把关
        if (query.durationMs > 0L && candidate.durationSec > 0) {
            val diff = kotlin.math.abs(query.durationMs / 1000L - candidate.durationSec.toLong())
            if (diff > FALLBACK_DURATION_MAX_DIFF_SEC) return false
        }
        return true
    }

    // ------------------------------------------------------------------ 封面 / 歌词

    fun fetchCoverUrl(source: String, picId: String, size: Int = 500, trackId: String? = null): String? {
        if (picId.startsWith("http://") || picId.startsWith("https://")) return picId
        if (source == MusicSources.NETEASE && !trackId.isNullOrBlank()) {
            return NeteaseSource.fetchCoverUrl(trackId)
        }
        val body = httpGet(buildUrl("types=pic&source=$source&id=$picId&size=$size")) ?: return null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        return json.optString("url").takeIf { it.startsWith("http") }
    }

    fun fetchLyric(source: String, lyricId: String): String? {
        if (source == MusicSources.NETEASE) {
            return NeteaseSource.fetchLyric(lyricId, cookie(NeteaseSource.ID))
        }
        val body = httpGet(buildUrl("types=lyric&source=$source&id=$lyricId")) ?: return null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        return json.optString("lyric").takeIf { it.isNotBlank() }
    }

    // ------------------------------------------------------------------ 歌单

    /**
     * 6.2：先走网易云直连（歌单 ID 即网易云歌单，实测可用；`v6/playlist/detail` 只回前 10 首，
     * 其余由 [completePlaylistTracks] 按 `trackIds` 批量补齐），失败才回落到可配置接口基址
     * （基址实测长期无响应，不能再排在前面拖住首屏）。
     */
    fun loadPlaylist(playlistId: String, displayTitle: String? = null): PlaylistLoadResult {
        val id = extractPlaylistId(playlistId)
            ?: return PlaylistLoadResult(null, emptyList(), "无效歌单 ID")

        val neteaseResult = completePlaylistTracks(id, loadPlaylistFromNeteaseDetail(id))
        if (neteaseResult.songs.isNotEmpty()) {
            return neteaseResult.withDisplayTitle(displayTitle)
        }

        val gdResult = completePlaylistTracks(id, loadPlaylistFromGdStudio(id))
        if (gdResult.songs.isNotEmpty()) {
            return gdResult.withDisplayTitle(displayTitle)
        }

        val error = gdResult.errorMessage ?: neteaseResult.errorMessage ?: "歌单不存在或暂无歌曲"
        val summary = neteaseResult.summary ?: gdResult.summary
        return PlaylistLoadResult(summary, emptyList(), error)
    }

    fun matchTrackOnApi(ref: OnlineTrackRef): OnlineTrackRef? {
        val results = searchSongs("${ref.title} ${ref.artist}", count = 8, source = ref.source)
        val best = results.firstOrNull { song ->
            normalize(song.title) == normalize(ref.title) &&
                normalize(song.artist).contains(normalize(ref.artist.split("/").first()).take(2))
        } ?: results.firstOrNull { normalize(it.title) == normalize(ref.title) }
        ?: return null
        val parts = MediaPath.parseOnline(best.path) ?: return null
        return ref.copy(
            source = parts.source,
            trackId = parts.trackId,
            picId = parts.picId ?: ref.picId
        )
    }

    fun refFromSong(song: Song): OnlineTrackRef? {
        val parts = MediaPath.parseOnline(song.path) ?: return null
        return OnlineTrackRef(
            localId = MediaPath.newLocalId(),
            title = song.title,
            artist = song.artist,
            album = parts.album.orEmpty(),
            source = parts.source,
            trackId = parts.trackId,
            picId = parts.picId ?: song.lrcPath?.removePrefix("pic:"),
            durationMs = song.durationMs
        )
    }

    // ------------------------------------------------------------------ 接口基址适配器（QQ / 酷狗 / 咪咕）

    private fun searchViaApiBase(keyword: String, page: Int, count: Int, source: String): SourceSearchResult {
        val encoded = URLEncoder.encode(keyword, Charsets.UTF_8.name())
        val body = httpGet(buildUrl("types=search&source=$source&name=$encoded&count=$count&pages=$page"))
            ?: return SourceSearchResult.Failed
        val songs = parseSearchArray(body, source) ?: return SourceSearchResult.Failed
        return SourceSearchResult.Ok(songs)
    }

    private fun resolveViaApiBase(source: String, trackId: String): SourceUrlResult {
        val br = settings.onlineMusicQuality
        val body = httpGet(buildUrl("types=url&source=$source&id=$trackId&br=$br"))
            ?: return SourceUrlResult.Failed
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return SourceUrlResult.Failed
        val url = json.optString("url").takeIf { it.isNotBlank() && it.startsWith("http") }
            ?: return SourceUrlResult.Unplayable
        return SourceUrlResult.Ok(url, json.optInt("br", br))
    }

    // ------------------------------------------------------------------ 旧在线歌单 / 搜索实现（保留）

    private fun loadPlaylistFromGdStudio(id: String): PlaylistLoadResult {
        val body = httpGet(
            buildUrl("types=playlist&source=netease&id=$id"),
            longTimeout = true
        ) ?: return PlaylistLoadResult(null, emptyList(), "网络请求失败")
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return PlaylistLoadResult(null, emptyList(), "解析歌单失败")

        val code = json.optInt("code", -1)
        if (code == 404) {
            val message = json.optString("message").ifBlank { json.optString("msg", "歌单不存在") }
            return PlaylistLoadResult(null, emptyList(), message)
        }

        val playlist = json.optJSONObject("playlist")
            ?: return PlaylistLoadResult(null, emptyList(), "歌单数据无效")

        val summary = summaryFromPlaylistObject(playlist, id)
        val tracks = parsePlaylistTrackArray(playlist.optJSONArray("tracks"))
        if (tracks.isNotEmpty()) {
            return PlaylistLoadResult(summary, tracks)
        }

        val trackCount = playlist.optInt("trackCount")
        return if (trackCount > 0) {
            PlaylistLoadResult(summary, emptyList(), "歌单歌曲加载失败，请稍后重试")
        } else {
            PlaylistLoadResult(summary, emptyList(), "歌单暂无歌曲")
        }
    }

    private fun loadPlaylistFromNeteaseDetail(id: String): PlaylistLoadResult {
        val url = "https://music.163.com/api/v6/playlist/detail?id=$id"
        val body = httpGet(url, neteaseHeaders(), longTimeout = true)
            ?: return PlaylistLoadResult(null, emptyList(), null)
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return PlaylistLoadResult(null, emptyList(), null)
        if (json.optInt("code") != 200) {
            return PlaylistLoadResult(null, emptyList(), null)
        }

        val playlist = json.optJSONObject("playlist")
            ?: return PlaylistLoadResult(null, emptyList(), null)

        val summary = summaryFromPlaylistObject(playlist, id)
        val tracks = parsePlaylistTrackArray(playlist.optJSONArray("tracks"))
        return PlaylistLoadResult(summary, tracks)
    }

    private fun completePlaylistTracks(id: String, result: PlaylistLoadResult): PlaylistLoadResult {
        val summary = result.summary ?: return result
        val expected = summary.trackCount
        if (expected <= 0 || result.songs.size >= expected) return result

        val trackIds = loadPlaylistTrackIds(id)
        if (trackIds.isEmpty()) return result

        val fetched = fetchSongsByNeteaseIds(trackIds)
        if (fetched.size > result.songs.size) {
            return PlaylistLoadResult(summary, fetched, result.errorMessage)
        }
        return result
    }

    private fun loadPlaylistTrackIds(id: String): List<String> {
        val url = "https://music.163.com/api/v6/playlist/detail?id=$id"
        val body = httpGet(url, neteaseHeaders(), longTimeout = true) ?: return emptyList()
        val playlist = runCatching { JSONObject(body) }.getOrNull()?.optJSONObject("playlist")
            ?: return emptyList()
        return extractTrackIds(playlist)
    }

    private fun fetchSongsByNeteaseIds(ids: List<String>): List<Song> {
        if (ids.isEmpty()) return emptyList()
        val byId = linkedMapOf<String, Song>()
        ids.chunked(200).forEach { batch ->
            val encodedIds = URLEncoder.encode(
                batch.joinToString(",", prefix = "[", postfix = "]"),
                Charsets.UTF_8.name()
            )
            val url = "https://music.163.com/api/song/detail/?ids=$encodedIds"
            val body = httpGet(url, neteaseHeaders()) ?: return@forEach
            val songs = runCatching { JSONObject(body) }.getOrNull()
                ?.optJSONArray("songs")
                ?.let { parsePlaylistTrackArray(it) }
                .orEmpty()
            songs.forEach { song ->
                MediaPath.parseOnline(song.path)?.trackId?.let { trackId ->
                    byId.putIfAbsent(trackId, song)
                }
            }
        }
        return ids.mapNotNull { byId[it] }
    }

    private fun extractTrackIds(playlist: JSONObject): List<String> {
        playlist.optJSONArray("trackIds")?.let { array ->
            val ids = buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i)
                    when {
                        item != null -> add(item.optLong("id").toString())
                        else -> array.optLong(i).takeIf { it > 0L }?.let { add(it.toString()) }
                    }
                }
            }
            if (ids.isNotEmpty()) return ids
        }
        return playlist.optJSONArray("tracks")?.let { array ->
            buildList {
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.optLong("id")?.takeIf { it > 0L }?.let { add(it.toString()) }
                }
            }
        }.orEmpty()
    }

    private fun parsePlaylistTrackArray(array: JSONArray?): List<Song> {
        if (array == null || array.length() == 0) return emptyList()
        val first = array.optJSONObject(0) ?: return emptyList()
        return when {
            first.has("ar") -> parseGdStudioTracks(array)
            first.has("artists") -> parseNeteaseDetailTracks(array)
            else -> emptyList()
        }
    }

    private fun searchPlaylistsViaCloudSearch(keyword: String, page: Int, count: Int): List<OnlinePlaylistSummary> {
        val encoded = URLEncoder.encode(keyword, Charsets.UTF_8.name())
        val offset = (page - 1).coerceAtLeast(0) * count
        val url = "https://music.163.com/api/cloudsearch/pc?s=$encoded&type=1000&offset=$offset&limit=$count"
        val body = httpGet(url, neteaseHeaders()) ?: return emptyList()
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        if (json.optInt("code") != 200) return emptyList()

        val playlists = json.optJSONObject("result")?.optJSONArray("playlists") ?: return emptyList()
        return buildList {
            for (i in 0 until playlists.length()) {
                val item = playlists.optJSONObject(i) ?: continue
                add(
                    OnlinePlaylistSummary(
                        id = item.optLong("id").toString(),
                        name = item.optString("name"),
                        coverUrl = normalizeCoverUrl(item.optString("coverImgUrl")),
                        trackCount = item.optInt("trackCount"),
                        playCount = item.optLong("playCount"),
                        subscribedCount = item.optLong("bookCount")
                    )
                )
            }
        }
    }

    private fun summaryFromPlaylistObject(playlist: JSONObject, fallbackId: String): OnlinePlaylistSummary {
        val id = playlist.optLong("id").takeIf { it > 0L }?.toString()
            ?: playlist.optString("id", fallbackId)
        return OnlinePlaylistSummary(
            id = id,
            name = playlist.optString("name"),
            coverUrl = normalizeCoverUrl(
                playlist.optString("coverImgUrl").ifBlank { playlist.optString("picUrl") }
            ),
            trackCount = playlist.optInt("trackCount"),
            playCount = playlist.optLong("playCount"),
            subscribedCount = playlist.optLong("subscribedCount", playlist.optLong("bookCount"))
        )
    }

    private fun PlaylistLoadResult.withDisplayTitle(displayTitle: String?): PlaylistLoadResult {
        if (displayTitle.isNullOrBlank() || summary == null) return this
        return copy(summary = summary.copy(name = displayTitle))
    }

    private fun buildUrl(query: String): String {
        val base = settings.onlineMusicApiUrl.trimEnd('/')
        val separator = if (base.contains('?')) "&" else "?"
        return if (base.endsWith(".php")) "$base?$query" else "$base$separator$query"
    }

    /** 解析接口基址搜索返回的数组；`body` 不是数组时返回 null（记「失败」而不是「零条」）。 */
    private fun parseSearchArray(body: String, fallbackSource: String): List<Song>? {
        val array = runCatching { JSONArray(body) }.getOrNull() ?: return null
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val artists = item.optJSONArray("artist")?.let { arr ->
                    (0 until arr.length()).joinToString("/") { idx -> arr.optString(idx) }
                }.orEmpty()
                add(
                    MediaPath.songFromOnlineSearch(
                        source = item.optString("source").ifBlank { fallbackSource },
                        trackId = item.optString("id"),
                        title = item.optString("name"),
                        artist = artists.ifBlank { "未知歌手" },
                        album = item.optString("album"),
                        picId = normalizePicId(
                            item.optString("pic_id"),
                            item.optLong("picId").takeIf { it > 0L }?.toString()
                        )
                    )
                )
            }
        }
    }

    private fun parseGdStudioTracks(array: JSONArray): List<Song> {
        return buildList {
            for (i in 0 until array.length()) {
                val track = array.optJSONObject(i) ?: continue
                val artists = track.optJSONArray("ar")?.let { arr ->
                    (0 until arr.length()).joinToString("/") { idx ->
                        arr.optJSONObject(idx)?.optString("name").orEmpty()
                    }
                }.orEmpty()
                val album = track.optJSONObject("al")
                add(
                    MediaPath.songFromOnlineSearch(
                        source = "netease",
                        trackId = track.optLong("id").toString(),
                        title = track.optString("name"),
                        artist = artists.ifBlank { "未知歌手" },
                        album = album?.optString("name").orEmpty(),
                        picId = normalizePicId(
                            album?.optLong("picId")?.toString(),
                            track.optLong("picId").takeIf { it > 0L }?.toString()
                        ),
                        durationMs = track.optLong("dt")
                    )
                )
            }
        }
    }

    /**
     * `/api/song/detail/` 返回的歌曲字段：`artists` / `album.picId` / `duration`（毫秒）。
     * 注意没有 `dt` 字段（那是歌单详情里的 `tracks` 用的），只读 `dt` 会让时长全变成 0。
     */
    private fun parseNeteaseDetailTracks(array: JSONArray): List<Song> {
        return buildList {
            for (i in 0 until array.length()) {
                val track = array.optJSONObject(i) ?: continue
                val artists = track.optJSONArray("artists")?.let { arr ->
                    (0 until arr.length()).joinToString("/") { idx ->
                        arr.optJSONObject(idx)?.optString("name").orEmpty()
                    }
                }.orEmpty()
                val album = track.optJSONObject("album")
                add(
                    MediaPath.songFromOnlineSearch(
                        source = "netease",
                        trackId = track.optLong("id").toString(),
                        title = track.optString("name"),
                        artist = artists.ifBlank { "未知歌手" },
                        album = album?.optString("name").orEmpty(),
                        picId = normalizePicId(
                            album?.optLong("picId")?.toString(),
                            track.optLong("picId").takeIf { it > 0L }?.toString()
                        ),
                        durationMs = track.optLong("dt").takeIf { it > 0L } ?: track.optLong("duration")
                    )
                )
            }
        }
    }

    private fun extractPlaylistId(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.all { it.isDigit() }) return trimmed
        Regex("id=(\\d+)").find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        Regex("(\\d{6,})").find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        return null
    }

    private fun normalizeCoverUrl(url: String?): String? {
        val value = url?.trim()?.takeIf { it.startsWith("http") } ?: return null
        return if (value.startsWith("http://")) "https://${value.removePrefix("http://")}" else value
    }

    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("\\s+"), "").replace(Regex("[()（）\\[\\]]"), "")

    private fun normalizePicId(vararg candidates: String?): String? {
        for (candidate in candidates) {
            val value = candidate?.trim()?.takeIf { it.isNotBlank() && it != "0" } ?: continue
            return value
        }
        return null
    }

    private fun cookie(platform: String): String? = accounts?.cookie(platform)

    private fun neteaseHeaders(): Map<String, String> = buildMap {
        put("Referer", "https://music.163.com/")
        cookie(MusicSources.NETEASE)?.let { put("Cookie", it) }
    }

    private fun httpGet(
        url: String,
        headers: Map<String, String> = emptyMap(),
        longTimeout: Boolean = false
    ): String? {
        val bases = listOfNotNull(
            settings.onlineMusicApiUrl.takeIf { it.isNotBlank() },
            settings.onlineMusicApiBackup.takeIf { it.isNotBlank() }
        ).distinct()
        for (base in bases) {
            val resolved = if (url.startsWith("http")) url else {
                val q = url.substringAfter('?', url)
                val endpoint = base.trimEnd('/')
                if (endpoint.endsWith(".php")) "$endpoint?$q" else "$endpoint?$q"
            }
            val result = httpGetOnce(resolved, headers, longTimeout)
            if (result != null) return result
        }
        if (url.startsWith("http")) return httpGetOnce(url, headers, longTimeout)
        return null
    }

    private fun httpGetOnce(
        url: String,
        headers: Map<String, String>,
        longTimeout: Boolean = false
    ): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = if (longTimeout) 15_000 else 10_000
            readTimeout = if (longTimeout) 45_000 else 12_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", Net.UA)
            setRequestProperty("Accept", "application/json, text/plain, */*")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val FALLBACK_DURATION_MAX_DIFF_SEC = 8L
    }
}

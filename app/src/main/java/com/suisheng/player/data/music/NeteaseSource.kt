package com.suisheng.player.data.music

import com.suisheng.player.model.Song
import com.suisheng.player.util.MediaPath
import org.json.JSONObject

/** 登录后拿到的账号展示信息（不含任何凭据）。 */
data class PlatformProfile(
    val userId: String,
    val nickname: String,
    val avatarUrl: String,
)

/**
 * 网易云音乐直连适配器（6.1）。
 *
 * ## 为什么是「直连」
 *
 * 5.x 的在线内容全部走用户配置的第三方接口基址（`SettingsRepository.onlineMusicApiUrl`）。
 * 6.1 实测：该基址不可用时整块在线功能连搜索都做不了，而平台自己的公开 Web 接口
 * （搜索 / 歌曲地址 / 歌词 / 账号信息）与扫码登录流程是可以直接调用的：
 *
 * - 搜索：`/api/search/get/web?s=&type=1&limit=&offset=`；
 * - 播放地址：`/api/song/enhance/player/url?ids=[id]&br=`（带登录 Cookie 时，账号有权限的曲目会返回地址）；
 * - 歌曲详情（封面）：`/api/song/detail/?ids=[id]`；
 * - 歌词：`/api/song/lyric?id=&lv=-1&kv=-1&tv=-1`；
 * - 账号信息：`/api/nuser/account/get`。
 *
 * 带 Cookie 的调用只在用户登录后发生；未登录时不带 `Cookie` 头。
 * 这里的解析函数都做成 `internal` 纯函数，单测直接喂样例 JSON，不联网。
 */
object NeteaseSource {

    const val ID = MusicSources.NETEASE
    private const val BASE = "https://music.163.com"
    private const val REFERER = "https://music.163.com/"

    private fun headers(cookie: String?): Map<String, String> = buildMap {
        put("Referer", REFERER)
        if (!cookie.isNullOrBlank()) put("Cookie", cookie)
    }

    fun search(keyword: String, page: Int, count: Int, cookie: String?): SourceSearchResult {
        if (keyword.isBlank()) return SourceSearchResult.Ok(emptyList())
        val offset = (page - 1).coerceAtLeast(0) * count
        val url = "$BASE/api/search/get/web?s=${Net.encode(keyword)}&type=1&limit=${count.coerceIn(1, 50)}&offset=$offset"
        val resp = Net.get(url, headers(cookie)) ?: return SourceSearchResult.Failed
        if (resp.code !in 200..299) return SourceSearchResult.Failed
        val songs = parseSearchResponse(resp.body) ?: return SourceSearchResult.Failed
        return SourceSearchResult.Ok(songs)
    }

    fun resolveUrl(trackId: String, bitrate: Int, cookie: String?): SourceUrlResult {
        val id = trackId.filter { it.isDigit() }
        if (id.isEmpty()) return SourceUrlResult.Failed
        val url = "$BASE/api/song/enhance/player/url?ids=%5B$id%5D&br=$bitrate"
        val resp = Net.get(url, headers(cookie)) ?: return SourceUrlResult.Failed
        if (resp.code !in 200..299) return SourceUrlResult.Failed
        return parseUrlResponse(resp.body, bitrate)
    }

    /** 封面：歌曲详情里的 `album.picUrl`（带 Referer 时是可直接下载的 https 地址）。 */
    fun fetchCoverUrl(trackId: String): String? {
        val id = trackId.filter { it.isDigit() }
        if (id.isEmpty()) return null
        val resp = Net.get("$BASE/api/song/detail/?ids=%5B$id%5D", headers(null)) ?: return null
        if (resp.code !in 200..299) return null
        return parseCoverResponse(resp.body)
    }

    /** 歌词（纯文本取回，供播放服务在换源后直接显示）。 */
    fun fetchLyric(trackId: String, cookie: String?): String? {
        val id = trackId.filter { it.isDigit() }
        if (id.isEmpty()) return null
        val resp = Net.get("$BASE/api/song/lyric?id=$id&lv=-1&kv=-1&tv=-1", headers(cookie)) ?: return null
        val json = runCatching { JSONObject(resp.body) }.getOrNull() ?: return null
        return json.optJSONObject("lrc")?.optString("lyric")?.takeIf { it.isNotBlank() }
    }

    /** 用 Cookie 换账号信息；Cookie 无效（401 / account 为空）返回 null。 */
    fun fetchAccount(cookie: String): PlatformProfile? {
        if (cookie.isBlank()) return null
        val resp = Net.get("$BASE/api/nuser/account/get", headers(cookie)) ?: return null
        if (resp.code !in 200..299) return null
        return parseAccountResponse(resp.body)
    }

    // ------------------------------------------------------------------ 纯解析

    internal fun parseSearchResponse(body: String): List<Song>? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val result = json.optJSONObject("result") ?: return emptyList()
        val songs = result.optJSONArray("songs") ?: return emptyList()
        val out = ArrayList<Song>(songs.length())
        for (i in 0 until songs.length()) {
            val item = songs.optJSONObject(i) ?: continue
            val trackId = item.optLong("id").takeIf { it > 0L }?.toString() ?: continue
            val title = item.optString("name").trim()
            if (title.isEmpty()) continue
            val artists = item.optJSONArray("artists")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx ->
                    arr.optJSONObject(idx)?.optString("name")?.takeIf { it.isNotBlank() }
                }.joinToString("/")
            }.orEmpty()
            val album = item.optJSONObject("album")
            val picId = album?.optLong("picId")?.takeIf { it > 0L }?.toString()
            out.add(
                MediaPath.songFromOnlineSearch(
                    source = ID,
                    trackId = trackId,
                    title = title,
                    artist = artists.ifBlank { "未知歌手" },
                    album = album?.optString("name").orEmpty(),
                    picId = picId,
                    durationMs = item.optLong("duration").coerceAtLeast(0L),
                )
            )
        }
        return out
    }

    internal fun parseUrlResponse(body: String, requestedBitrate: Int): SourceUrlResult {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return SourceUrlResult.Failed
        val data = json.optJSONArray("data") ?: return SourceUrlResult.Failed
        val item = data.optJSONObject(0) ?: return SourceUrlResult.Unplayable
        val url = item.optString("url")
        if (!url.startsWith("http")) return SourceUrlResult.Unplayable
        val br = item.optInt("br").takeIf { it > 0 } ?: requestedBitrate
        return SourceUrlResult.Ok(url, br)
    }

    internal fun parseCoverResponse(body: String): String? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val songs = json.optJSONArray("songs") ?: return null
        val song = songs.optJSONObject(0) ?: return null
        val url = song.optJSONObject("album")?.optString("picUrl")
            ?.ifBlank { song.optJSONObject("al")?.optString("picUrl").orEmpty() }
            .orEmpty()
        return url.takeIf { it.startsWith("http") }?.replace("http://", "https://")
    }

    internal fun parseAccountResponse(body: String): PlatformProfile? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val profile = json.optJSONObject("profile") ?: return null
        val userId = profile.optLong("userId").takeIf { it > 0L }?.toString() ?: return null
        val nickname = profile.optString("nickname").ifBlank { profile.optString("userName") }.trim()
        if (nickname.isEmpty()) return null
        val avatar = profile.optString("avatarUrl").trim()
        return PlatformProfile(userId = userId, nickname = nickname, avatarUrl = avatar)
    }
}

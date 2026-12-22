package com.suisheng.player.data.music

import com.suisheng.player.model.OnlineChart
import com.suisheng.player.model.OnlinePlaylistCategory
import com.suisheng.player.model.OnlinePlaylistSummary
import com.suisheng.player.model.PlatformPlaylistGroups
import org.json.JSONArray
import org.json.JSONObject

/**
 * 网易云浏览类接口（6.2）：榜单、推荐歌单、分类、分类歌单、登录用户歌单。
 *
 * 全部直连 `music.163.com`（带 `Referer`；需要登录的带 Cookie），不依赖第三方接口基址。
 * 失败一律返回 null（与「成功但没有内容」的空列表分开），纯解析函数单独拆开便于 JVM 单测。
 *
 * 实测（2026-12）：
 * - 榜单列表 `/api/toplist` → `list[]`（id/name/coverImgUrl/updateFrequency/description/…）；
 * - 推荐歌单 `/api/personalized/playlist?limit=` → `result[]`（`picUrl`，`playCount` 是浮点）；
 * - 分类目录 `/api/playlist/catalogue` → `all` + `sub[]`（`hot` 标记热门分类）；
 * - 分类歌单 `/api/playlist/list?cat=&order=hot&offset=&limit=&total=true` → `playlists[]`；
 * - 用户歌单 `/api/user/playlist?uid=&offset=0&limit=100&includeVideo=true`（Cookie）→ `playlist[]`。
 */
object NeteaseBrowse {

    private const val REFERER = "https://music.163.com/"
    private const val BASE = "https://music.163.com"

    /** 榜单列表（含封面 / 更新频率 / 简介）。 */
    fun fetchCharts(): List<OnlineChart>? {
        val json = getJson("$BASE/api/toplist", headers()) ?: return null
        return parseCharts(json)
    }

    /** 推荐歌单（首页「推荐」）。 */
    fun fetchRecommendedPlaylists(limit: Int = 30): List<OnlinePlaylistSummary>? {
        val count = limit.coerceIn(1, 30)
        val json = getJson("$BASE/api/personalized/playlist?limit=$count", headers()) ?: return null
        return parsePlaylists(json.optJSONArray("result"))
    }

    /** 歌单分类（「全部」+ 平台标为热门的分类）。 */
    fun fetchCategories(): List<OnlinePlaylistCategory>? {
        val json = getJson("$BASE/api/playlist/catalogue", headers()) ?: return null
        return parseCategories(json)
    }

    /** 某个分类下的歌单（按热度，分页）。 */
    fun fetchCategoryPlaylists(
        category: String,
        offset: Int,
        limit: Int = 30,
    ): List<OnlinePlaylistSummary>? {
        val cat = category.ifBlank { "全部" }
        val url = "$BASE/api/playlist/list?cat=${Net.encode(cat)}" +
            "&order=hot&offset=${offset.coerceAtLeast(0)}&limit=${limit.coerceIn(1, 50)}&total=true"
        val json = getJson(url, headers()) ?: return null
        return parsePlaylists(json.optJSONArray("playlists"))
    }

    /** 登录账号的歌单（我创建的 / 我收藏的）。未登录不应调用。 */
    fun fetchUserPlaylists(uid: String, cookie: String?): PlatformPlaylistGroups? {
        if (uid.isBlank() || cookie.isNullOrBlank()) return null
        val url = "$BASE/api/user/playlist?uid=${Net.encode(uid)}&offset=0&limit=100&includeVideo=true"
        val json = getJson(url, headers(cookie)) ?: return null
        return parseUserPlaylists(uid, json)
    }

    // ------------------------------------------------------------------ 解析（纯函数）

    internal fun parseCharts(json: JSONObject): List<OnlineChart>? {
        val array = json.optJSONArray("list") ?: return null
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optLong("id").takeIf { it > 0L }?.toString() ?: continue
                val name = item.optString("name").trim().takeIf { it.isNotEmpty() } ?: continue
                add(
                    OnlineChart(
                        id = id,
                        name = name,
                        coverUrl = coverUrl(item.optString("coverImgUrl")),
                        updateFrequency = item.optString("updateFrequency").trim(),
                        description = item.optString("description").trim(),
                        trackCount = item.optInt("trackCount"),
                        playCount = longOf(item, "playCount"),
                    )
                )
            }
        }
    }

    internal fun parseCategories(json: JSONObject): List<OnlinePlaylistCategory>? {
        val sub = json.optJSONArray("sub") ?: return null
        val result = ArrayList<OnlinePlaylistCategory>()
        result.add(
            OnlinePlaylistCategory(
                name = "全部",
                count = json.optJSONObject("all")?.optInt("resourceCount") ?: 0,
            )
        )
        val others = ArrayList<OnlinePlaylistCategory>()
        for (i in 0 until sub.length()) {
            val item = sub.optJSONObject(i) ?: continue
            val name = item.optString("name").trim().takeIf { it.isNotEmpty() } ?: continue
            if (name == "全部") continue
            val category = OnlinePlaylistCategory(name = name, count = item.optInt("resourceCount"))
            if (item.optBoolean("hot")) result.add(category) else others.add(category)
        }
        // 热门分类排前面；其余分类只补一部分，避免分类条长到要横滑半天
        result.addAll(others.take(MAX_OTHER_CATEGORIES))
        return result
    }

    internal fun parsePlaylists(array: JSONArray?): List<OnlinePlaylistSummary>? {
        if (array == null) return null
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                add(summaryOf(item))
            }
        }
    }

    internal fun parseUserPlaylists(uid: String, json: JSONObject): PlatformPlaylistGroups? {
        val array = json.optJSONArray("playlist") ?: return null
        val created = ArrayList<OnlinePlaylistSummary>()
        val subscribed = ArrayList<OnlinePlaylistSummary>()
        val uidLong = uid.toLongOrNull()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val summary = summaryOf(item)
            val creatorId = item.optJSONObject("creator")?.optLong("userId")
            // 平台不单独给「我创建的 / 我收藏的」标记：creator.userId 等于本人 uid 就是创建的
            val mine = uidLong != null && creatorId == uidLong
            if (mine) created.add(summary) else subscribed.add(summary)
        }
        return PlatformPlaylistGroups(created, subscribed)
    }

    private fun summaryOf(item: JSONObject): OnlinePlaylistSummary {
        return OnlinePlaylistSummary(
            id = item.optLong("id").takeIf { it > 0L }?.toString() ?: item.optString("id"),
            name = item.optString("name").trim(),
            coverUrl = coverUrl(item.optString("coverImgUrl").ifBlank { item.optString("picUrl") }),
            trackCount = item.optInt("trackCount"),
            playCount = longOf(item, "playCount"),
            subscribedCount = longOf(item, "subscribedCount").let { if (it > 0L) it else longOf(item, "bookCount") },
            creator = item.optJSONObject("creator")?.optString("nickname")?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    /** 列表里自报的数字：`playCount` 在推荐接口里是浮点（`2.52E7`），按 Number 统一取整。 */
    private fun longOf(obj: JSONObject, key: String): Long = when (val value = obj.opt(key)) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: value.toDoubleOrNull()?.toLong() ?: 0L
        else -> 0L
    }

    /**
     * 封面 URL 规整：统一 https、去掉网易云图 URL 上那一长串文字水印参数，
     * 再按 240px 缩略图请求（车机列表不需要原图）。
     */
    internal fun coverUrl(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.startsWith("http") } ?: return null
        val https = if (value.startsWith("http://")) "https://${value.removePrefix("http://")}" else value
        return if (https.contains("music.126.net")) {
            "${https.substringBefore('?')}?param=240y240"
        } else {
            https
        }
    }

    private fun headers(cookie: String? = null): Map<String, String> = buildMap {
        put("Referer", REFERER)
        if (!cookie.isNullOrBlank()) put("Cookie", cookie)
    }

    private fun getJson(url: String, headers: Map<String, String>): JSONObject? {
        val response = Net.get(url, headers, connectTimeoutMs = 8_000, readTimeoutMs = 15_000) ?: return null
        if (response.code !in 200..299) return null
        val json = runCatching { JSONObject(response.body) }.getOrNull() ?: return null
        if (json.has("code") && json.optInt("code", 200) != 200) return null
        return json
    }

    /** 热门分类之外最多再补几个（热门通常 20 个上下）。 */
    private const val MAX_OTHER_CATEGORIES = 8
}

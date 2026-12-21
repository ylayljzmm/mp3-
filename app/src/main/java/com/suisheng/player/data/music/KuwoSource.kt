package com.suisheng.player.data.music

import com.suisheng.player.data.SongMatchPolicy
import com.suisheng.player.model.Song
import com.suisheng.player.util.MediaPath

/**
 * 酷我音乐直连适配器（6.1 新增的平台）。
 *
 * 接口形式（实测，HTTPS 可用；应用默认禁止明文 HTTP，所以统一走 https）：
 * - 搜索：`https://search.kuwo.cn/r.s?all=&ft=music&itemset=web_2013&client=kt&pn=&rn=&rformat=json&encoding=utf8`
 *   返回的是**单引号**的类 JSON 文本（`'abslist':[{...}]`），不是标准 JSON，
 *   所以这里用一个只在 `abslist` 数组内逐字段取值的解析器（见 [parseSearchResponse]）；
 * - 播放地址：`https://antiserver.kuwo.cn/anti.s?type=convert_url&format=mp3&response=url&rid=MUSIC_<id>`
 *   直接回一行纯文本 URL（音频地址本身可能是 http，ExoPlayer 按流地址加载不受应用明文策略限制的那部分以实测为准）。
 *
 * 搜索排序：酷我的结果里经常混着「(KTV版伴奏)」「(DJ版)」这类变体，前排甚至还可能是它们；
 * 这里用与歌曲匹配同一份变体词表 [SongMatchPolicy.variantMarkers]，把带变体标记的条目
 * **稳定地挪到末尾**（不删除：冷门歌可能只有那一版）。
 */
object KuwoSource {

    const val ID = MusicSources.KUWO

    fun search(keyword: String, page: Int, count: Int): SourceSearchResult {
        if (keyword.isBlank()) return SourceSearchResult.Ok(emptyList())
        val pn = (page - 1).coerceAtLeast(0)
        val url = "https://search.kuwo.cn/r.s?all=${Net.encode(keyword)}" +
            "&ft=music&itemset=web_2013&client=kt&pn=$pn&rn=${count.coerceIn(1, 50)}" +
            "&rformat=json&encoding=utf8"
        val resp = Net.get(url, mapOf("Referer" to "https://www.kuwo.cn/")) ?: return SourceSearchResult.Failed
        if (resp.code !in 200..299) return SourceSearchResult.Failed
        val songs = parseSearchResponse(resp.body) ?: return SourceSearchResult.Failed
        return SourceSearchResult.Ok(songs)
    }

    fun resolveUrl(trackId: String): SourceUrlResult {
        val id = trackId.filter { it.isDigit() }
        if (id.isEmpty()) return SourceUrlResult.Failed
        val url = "https://antiserver.kuwo.cn/anti.s?type=convert_url&format=mp3&response=url&rid=MUSIC_$id"
        val resp = Net.get(url, mapOf("Referer" to "https://www.kuwo.cn/")) ?: return SourceUrlResult.Failed
        if (resp.code !in 200..299) return SourceUrlResult.Failed
        // 接口偶尔回 http 的 CDN 地址；应用未开启明文流量，统一升到 https（实测 CDN 支持 https）
        val playUrl = resp.body.trim().let {
            if (it.startsWith("http://")) "https://" + it.removePrefix("http://") else it
        }
        return if (playUrl.startsWith("http")) {
            SourceUrlResult.Ok(playUrl, 128)
        } else {
            SourceUrlResult.Failed
        }
    }

    // ------------------------------------------------------------------ 纯解析

    /**
     * 解析 `r.s` 的搜索结果；响应里根本没有 `abslist`（被劫持 / 返回错误页）时返回 null，
     * 让调用方记成「失败」而不是「零条结果」。
     */
    internal fun parseSearchResponse(body: String): List<Song>? {
        val listKey = body.indexOf("'abslist'")
        if (listKey < 0) return null
        val arrStart = body.indexOf('[', listKey)
        if (arrStart < 0) return null
        val items = extractObjects(body, arrStart + 1)
        val parsed = ArrayList<Song>(items.size)
        for (item in items) {
            val rid = field(item, "MUSICRID")?.filter { it.isDigit() }?.takeIf { it.isNotEmpty() } ?: continue
            val title = (field(item, "SONGNAME") ?: field(item, "NAME"))?.trim().orEmpty()
            if (title.isEmpty()) continue
            val artist = field(item, "ARTIST")?.replace("&nbsp;", " ")?.trim().orEmpty()
            val album = field(item, "ALBUM")?.trim().orEmpty()
            val durationSec = field(item, "DURATION")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            parsed.add(
                MediaPath.songFromOnlineSearch(
                    source = ID,
                    trackId = rid,
                    title = title,
                    artist = artist.ifBlank { "未知歌手" },
                    album = album,
                    picId = null,
                    durationMs = durationSec * 1000L,
                )
            )
        }
        // 稳定分区：无变体标记的在前，带标记的挪到末尾
        val normal = ArrayList<Song>(parsed.size)
        val variants = ArrayList<Song>()
        for (song in parsed) {
            if (SongMatchPolicy.variantMarkers(song.title).isEmpty()) normal.add(song) else variants.add(song)
        }
        return normal + variants
    }

    /** 从 `start`（指向数组第一个元素附近）开始，按花括号配对切出数组内的对象文本。 */
    private fun extractObjects(body: String, start: Int): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var objStart = -1
        var i = start
        var inQuote = false
        while (i < body.length) {
            val ch = body[i]
            if (inQuote) {
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == '\'') inQuote = false
            } else {
                when (ch) {
                    '\'' -> inQuote = true
                    '{' -> {
                        if (depth == 0) objStart = i
                        depth++
                    }
                    '}' -> {
                        depth--
                        if (depth == 0 && objStart >= 0) {
                            out.add(body.substring(objStart, i + 1))
                            objStart = -1
                        }
                    }
                    ']' -> if (depth == 0) return out
                }
            }
            i++
        }
        return out
    }

    private fun field(item: String, name: String): String? {
        val regex = Regex("'" + Regex.escape(name) + "'\\s*:\\s*'((?:[^'\\\\]|\\\\.)*)'")
        val match = regex.find(item) ?: return null
        return match.groupValues[1]
            .replace("\\'", "'")
            .replace("\\/", "/")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
    }
}

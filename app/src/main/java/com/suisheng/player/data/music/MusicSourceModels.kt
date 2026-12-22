package com.suisheng.player.data.music

import com.suisheng.player.R
import com.suisheng.player.data.SongMatchPolicy
import com.suisheng.player.model.Song
import kotlin.math.abs

/**
 * 在线音源的静态描述（6.1 音源注册表）。
 *
 * 注册表是「平台」这件事的唯一来源：在线页的来源筛选项、平台账号页的行、
 * 搜索失败提示里的平台名，全部读这里；界面文案只用 [labelRes] 翻出来的本地化名字，
 * 不解析 id、不硬编码平台名。
 *
 * - [direct]：该平台是否有直连适配器（不依赖「在线音乐接口地址」这个第三方基址）；
 *   直连源在基址不可达时仍然可用，这是 6.1「失败隔离」的基础；
 * - [supportsLogin]：该平台是否具备可用的登录方式。6.3 起五个平台都已验证：
 *   网易云 / 酷狗为 App 扫码 + Cookie，QQ 音乐为微信扫码 + Cookie，酷我 / 咪咕为 Cookie 登录
 *   （平台没有公开扫码通道，登录面板直接进粘贴 Cookie 页）。
 */
data class MusicSourceSpec(
    val id: String,
    val labelRes: Int,
    val direct: Boolean,
    val supportsLogin: Boolean,
)

object MusicSources {
    const val NETEASE = "netease"
    const val KUWO = "kuwo"
    const val TENCENT = "tencent"
    const val KUGOU = "kugou"
    const val MIGU = "migu"

    /** 搜索合并与来源筛选的展示顺序：可直连的排前面。 */
    val defaultOrder: List<String> = listOf(NETEASE, KUWO, TENCENT, KUGOU, MIGU)

    private val specs: List<MusicSourceSpec> = listOf(
        MusicSourceSpec(NETEASE, R.string.lyric_provider_netease, direct = true, supportsLogin = true),
        MusicSourceSpec(KUWO, R.string.music_source_kuwo, direct = true, supportsLogin = true),
        MusicSourceSpec(TENCENT, R.string.lyric_provider_qq, direct = false, supportsLogin = true),
        MusicSourceSpec(KUGOU, R.string.lyric_provider_kugou, direct = false, supportsLogin = true),
        MusicSourceSpec(MIGU, R.string.lyric_provider_migu, direct = false, supportsLogin = true),
    )

    fun all(): List<MusicSourceSpec> = specs

    fun spec(id: String): MusicSourceSpec? = specs.firstOrNull { it.id == id }

    fun isKnown(id: String): Boolean = specs.any { it.id == id }

    /** 已本地化的平台名；未知 id 回落成「在线音乐」。 */
    fun labelRes(id: String): Int = spec(id)?.labelRes ?: R.string.music_source_unknown
}

/** 单源搜索的结果：失败与「成功但零条」必须分开，否则提示会把断网说成没搜到。 */
sealed interface SourceSearchResult {
    data class Ok(val songs: List<Song>) : SourceSearchResult
    object Failed : SourceSearchResult
}

/** 单源取播放地址的结果。 */
sealed interface SourceUrlResult {
    data class Ok(val url: String, val bitrate: Int) : SourceUrlResult

    /** 平台明确回了「放不了」（无版权 / 需会员 / 地址为空）。 */
    object Unplayable : SourceUrlResult

    /** 网络不通或响应不可解析。 */
    object Failed : SourceUrlResult
}

/**
 * 一次「全平台搜索」的汇总。
 *
 * [perSource] 只包含**成功**的平台（哪怕结果为空列表）；[failedSources] 是连不上的平台。
 * 这样界面可以同时给出「网易云 12 首 · 酷我 8 首」和「QQ 音乐暂时连不上」。
 */
data class MultiSearchResult(
    val keyword: String,
    val perSource: Map<String, List<Song>>,
    val failedSources: List<String>,
) {
    val merged: List<Song> get() = MultiSourceMerge.merge(perSource)
    val totalCount: Int get() = perSource.values.sumOf { it.size }
    val allFailed: Boolean get() = perSource.isEmpty() && failedSources.isNotEmpty()
}

/**
 * 多平台搜索结果的合并（纯逻辑，可单测）。
 *
 * 规则：
 * 1. 按 [MusicSources.defaultOrder] 的顺序拼接（直连源在前）；
 * 2. 跨平台去重：归一化标题相同 + 归一化首位歌手相同 + 时长接近（任一未知，或差 ≤3 秒）
 *    视为同一首歌，只保留先出现的那个平台（「自动换源」仍能在播放失败时兜到另一家）。
 */
object MultiSourceMerge {

    private const val SAME_TRACK_DURATION_TOLERANCE_MS = 3_000L

    fun merge(
        perSource: Map<String, List<Song>>,
        order: List<String> = MusicSources.defaultOrder,
    ): List<Song> {
        val out = ArrayList<Song>()
        val seen = ArrayList<Triple<String, String, Long>>()
        for (source in order) {
            val songs = perSource[source] ?: continue
            for (song in songs) {
                val titleKey = SongMatchPolicy.normalizeTitle(song.title)
                val artistKey = SongMatchPolicy.normalizeTitle(
                    song.artist.substringBefore('/').substringBefore('、').trim()
                )
                val duplicate = seen.any { (t, a, d) ->
                    t == titleKey && a == artistKey &&
                        (d == 0L || song.durationMs == 0L ||
                            abs(d - song.durationMs) <= SAME_TRACK_DURATION_TOLERANCE_MS)
                }
                if (!duplicate) {
                    out.add(song)
                    seen.add(Triple(titleKey, artistKey, song.durationMs))
                }
            }
        }
        return out
    }
}

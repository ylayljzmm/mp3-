package com.suisheng.player.data

import android.content.Context
import com.suisheng.player.model.MatchMode
import com.suisheng.player.model.Song
import com.suisheng.player.model.SongMatchState
import org.json.JSONObject
import java.io.File

/**
 * 每首歌的匹配记录落盘（`filesDir/song_match_state.json`）。
 *
 * ## 为什么单独一个文件、不塞进 `mp3_player_settings`
 *
 * 这份数据是**每曲一条**、会随曲库长大，和偏好项混在一个 prefs 里会拖慢每次读设置
 * （设置是 8Hz 播放回调也会碰的东西）。单独一个 JSON 文件，读一次进内存、之后只走内存。
 *
 * ## 明确不存任何凭据
 *
 * 只存 `mode / providerId / trackTitle / trackArtist / 时间戳` —— 没有账号、没有 Cookie、
 * 没有接口地址。6.1 接平台账号时会有独立的凭据存储，两者互不引用。
 *
 * ## 锁与线程
 *
 * 全部入口 `synchronized(this)`：服务在 `metadataScope`（IO）里写，播放页可能同时读。
 * 锁的粒度是实例，而 store 在 loader 里是单例，够用。写盘也在锁内 —— 文件只有几 KB，
 * 一次 `writeText` 覆盖，不值得为它再开一个写队列。
 */
class SongMatchStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, STORE_FILE)

    /** 内存缓存：首次访问时整体读进来。 */
    private val entries = HashMap<String, SongMatchState>()
    private var loaded = false

    /** 读一首歌的记录；没有记录就是默认的 [MatchMode.AUTO]。 */
    fun state(song: Song): SongMatchState = synchronized(this) {
        ensureLoaded()
        entries[keyOf(song)] ?: SongMatchState()
    }

    /**
     * 自动采用成功：记下这一版是谁给的，并把退避位清掉。
     *
     * 模式仍是 [MatchMode.AUTO] —— 这不是用户的选择，下次本地没词了还可以再自动挑。
     */
    fun markAutoAdopted(song: Song, candidate: LyricCandidate, nowMs: Long) = synchronized(this) {
        ensureLoaded()
        val key = keyOf(song)
        val old = entries[key] ?: SongMatchState()
        entries[key] = old.copy(
            mode = MatchMode.AUTO,
            providerId = candidate.providerId,
            trackTitle = candidate.title,
            trackArtist = candidate.artist,
            updatedAtMs = nowMs,
            lastNoCandidateAtMs = 0L,
        )
        persist()
        prune()
    }

    /**
     * 有候选但没过门槛：清掉退避位，**不写任何歌词**。
     *
     * 必须清退避：否则用户刚看到「找到 3 个可能」，切走再切回来反而变成
     * 「没有找到这首的歌词」（退避里不再请求），看起来像候选凭空消失。
     * 模式不动 —— 人工选过版本的歌不该因为一次自动搜索被降级。
     */
    fun markPending(song: Song, nowMs: Long) = synchronized(this) {
        ensureLoaded()
        val key = keyOf(song)
        val old = entries[key] ?: SongMatchState()
        entries[key] = old.copy(lastNoCandidateAtMs = 0L, updatedAtMs = nowMs)
        persist()
    }

    /** 一条候选都没有：记下时刻，24h 内不再自动重试。 */
    fun markNoCandidate(song: Song, nowMs: Long) = synchronized(this) {
        ensureLoaded()
        val key = keyOf(song)
        val old = entries[key] ?: SongMatchState()
        entries[key] = old.copy(lastNoCandidateAtMs = nowMs, updatedAtMs = nowMs)
        persist()
    }

    /** 用户点了「用这一版」：此后这首歌不再自动换词。 */
    fun markConfirmed(song: Song, candidate: LyricCandidate, coverReplaced: Boolean) = synchronized(this) {
        ensureLoaded()
        val key = keyOf(song)
        val old = entries[key] ?: SongMatchState()
        entries[key] = old.copy(
            mode = MatchMode.CONFIRMED,
            providerId = candidate.providerId,
            trackTitle = candidate.title,
            trackArtist = candidate.artist,
            coverReplaced = coverReplaced,
            updatedAtMs = System.currentTimeMillis(),
            lastNoCandidateAtMs = 0L,
        )
        persist()
        prune()
    }

    /**
     * 标记 / 撤销「这是纯音乐」。
     *
     * 撤销时连退避位一起清掉：用户的意思是「现在再去帮我找一次」，不能因为上次没搜到
     * 就继续按 24h 退避挡着。
     */
    fun setInstrumental(song: Song, instrumental: Boolean) = synchronized(this) {
        ensureLoaded()
        val key = keyOf(song)
        val old = entries[key] ?: SongMatchState()
        entries[key] = if (instrumental) {
            old.copy(
                mode = MatchMode.INSTRUMENTAL,
                providerId = null,
                trackTitle = null,
                trackArtist = null,
                updatedAtMs = System.currentTimeMillis(),
                lastNoCandidateAtMs = 0L,
            )
        } else {
            old.copy(
                mode = MatchMode.AUTO,
                providerId = null,
                trackTitle = null,
                trackArtist = null,
                coverReplaced = false,
                updatedAtMs = System.currentTimeMillis(),
                lastNoCandidateAtMs = 0L,
            )
        }
        persist()
    }

    /**
     * 「取消匹配，回到自动挑」：整条记录删掉 = 回到 AUTO + 清退避。
     *
     * 刻意**不删已经落盘的 `.lrcx`**：那是用户看得见的歌词文件，删掉属破坏性操作；
     * 而重跑自动流时若又匹配到同一版，本来就会把它覆盖回去。
     */
    fun clear(song: Song) = synchronized(this) {
        ensureLoaded()
        if (entries.remove(keyOf(song)) != null) persist()
    }

    /** 条目过多时按 `updatedAtMs` 淘汰最老的，防止文件无限长。 */
    fun prune() = synchronized(this) {
        ensureLoaded()
        if (entries.size <= MAX_ENTRIES) return@synchronized
        val kept = entries.entries.sortedByDescending { it.value.updatedAtMs }.take(MAX_ENTRIES)
        entries.clear()
        kept.forEach { (key, value) -> entries[key] = value }
        persist()
    }

    // ---------------------------------------------------------------- 落盘

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val text = runCatching { if (file.isFile) file.readText() else null }.getOrNull() ?: return
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return
        val songs = root.optJSONObject(FIELD_SONGS) ?: return
        songs.keys().forEach { key ->
            val item = songs.optJSONObject(key) ?: return@forEach
            entries[key] = fromJson(item)
        }
    }

    private fun persist() {
        val songs = JSONObject()
        entries.forEach { (key, value) -> songs.put(key, toJson(value)) }
        val root = JSONObject().apply {
            put(FIELD_VERSION, FORMAT_VERSION)
            put(FIELD_SONGS, songs)
        }
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(root.toString())
        }
    }

    private fun toJson(state: SongMatchState): JSONObject = JSONObject().apply {
        put("mode", state.mode.name)
        state.providerId?.let { put("providerId", it) }
        state.trackTitle?.let { put("trackTitle", it) }
        state.trackArtist?.let { put("trackArtist", it) }
        put("coverReplaced", state.coverReplaced)
        put("updatedAtMs", state.updatedAtMs)
        put("lastNoCandidateAtMs", state.lastNoCandidateAtMs)
    }

    /** 字段缺省一律回落到默认值：老版本写的文件、手改坏的文件都不该让播放链崩。 */
    private fun fromJson(obj: JSONObject): SongMatchState = SongMatchState(
        mode = runCatching { MatchMode.valueOf(obj.optString("mode")) }.getOrDefault(MatchMode.AUTO),
        providerId = obj.stringOrNull("providerId"),
        trackTitle = obj.stringOrNull("trackTitle"),
        trackArtist = obj.stringOrNull("trackArtist"),
        coverReplaced = obj.optBoolean("coverReplaced", false),
        updatedAtMs = obj.optLong("updatedAtMs", 0L),
        lastNoCandidateAtMs = obj.optLong("lastNoCandidateAtMs", 0L),
    )

    private fun JSONObject.stringOrNull(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

    private fun keyOf(song: Song): String =
        PerSongLyricPrefs.songKey(song.path, song.title, song.artist)

    private companion object {
        /** 与 `PerSongLyricPrefs` / 备份排除规则里的文件名必须一致。 */
        const val STORE_FILE = "song_match_state.json"

        const val FIELD_VERSION = "v"
        const val FIELD_SONGS = "songs"
        const val FORMAT_VERSION = 1

        /** 上限 2000 首：约等于一个中等曲库，超出按时间淘汰最老的。 */
        const val MAX_ENTRIES = 2000
    }
}

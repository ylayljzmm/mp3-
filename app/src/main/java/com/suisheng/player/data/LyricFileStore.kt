package com.suisheng.player.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.suisheng.player.lrc.LrcParser
import com.suisheng.player.lrc.LyricDocument
import com.suisheng.player.model.LrcLine
import com.suisheng.player.model.Song
import com.suisheng.player.util.MediaPath
import java.io.File
import java.security.MessageDigest

/**
 * 歌词与歌曲同目录存放（同名 `.lrc`），卸载 App 后仍保留。
 *
 * ## 两种后缀的分工
 *
 * - `.lrc` —— 标准单轨格式。**可能是用户自己放的、也可能是别的软件写的**，
 *   本 App 只在「用户显式要求重新获取」之外的情况下**永不改写它**；
 * - `.lrcx` —— 本项目的多轨格式（原文 + 译文 + 注音 + 文件内偏移），
 *   用私有 `#@` 前缀行承载附加信息，标准播放器打开时只看到干净的原文行。
 *
 * 读取顺序上 `.lrcx` 优先于 `.lrc`：`.lrcx` 是「更全的那一份」，而用户手放的 `.lrc`
 * 依然能正常读到（没有 `.lrcx` 时回退）。
 *
 * ## 为什么不能把译文塞进 `.lrc`
 *
 * 有些软件（以及本 App 的旧版本）习惯把译文写成两行同时间戳的 `[mm:ss.xx]`，
 * 这会直接污染 `findState` 的进度判定。`.lrcx` 用 `#@t` 前缀把它变成真正的附加轨，
 * 旧解析器因为拿不到时间标签会整行丢弃，反向兼容不需要迁移脚本。
 *
 * ## 私有兜底（6.2）
 *
 * Android 10+ 分区存储下，音频同目录（`/storage/...`、存储卡、U 盘）往往不允许写
 * 非媒体文件，本 App 也没有全盘文件权限。写可见位置失败时一律回落到
 * `filesDir/song_lyrics/<路径哈希>.lrcx`（应用私有、持久、卸载才清），
 * 读 / 删 / 列举 / hasAny 全部纳入它；可见位置写得进时仍优先写可见的 `.lrcx`。
 */
object LyricFileStore {

    /** 本项目多轨歌词的后缀（不含点）。 */
    const val EXT_MULTI_TRACK = "lrcx"

    /** 私有兜底歌词目录（`filesDir/song_lyrics`）。 */
    const val PRIVATE_DIR = "song_lyrics"

    // ---------------------------------------------------------------- 旧接口（单轨 .lrc）

    /**
     * 读单轨歌词行。
     *
     * 保留给「只关心原文行」的老链路（扫描器、`readLocalLyrics`）；
     * 需要译文/注音/偏移的调用方请用 [readDocument]。
     */
    fun read(context: Context, song: Song): List<LrcLine>? {
        song.lrcPath?.let { path ->
            if (!isMetadataMarker(path)) {
                readAtPath(context, path)?.let { return it }
            }
        }
        if (MediaPath.isStream(song.path)) {
            onlineFile(context, song, LRC).takeIf { it.exists() }?.let { file ->
                readAtPath(context, file.absolutePath)?.let { return it }
            }
        }
        privateDocumentPath(context, song)?.let { path ->
            readAtPath(context, path)?.let { return it }
        }
        resolveSidecarPath(context, song)?.let { path ->
            readAtPath(context, path)?.let { return it }
        }
        return null
    }

    /** 写单轨 `.lrc`（只在迁移旧缓存时用；联网取词一律走 [saveDocument]）。 */
    fun save(context: Context, song: Song, lrcText: String): String? =
        writeText(context, song, lrcText, LRC)

    // ---------------------------------------------------------------- 多轨文档

    /**
     * 读完整歌词文档（带译文 / 注音 / 文件内偏移）。
     *
     * 顺序固定为：同名 `.lrcx` → `song.lrcPath` → 在线缓存 `.lrcx` → 同名 `.lrc`。
     * 把 `.lrcx` 排在最前是因为它承载的轨更全；`song.lrcPath` 排在 `resolveDocumentPath`
     * 之后，是因为历史数据里 `lrcPath` 可能指向一份已被 `.lrcx` 取代的 `.lrc`。
     */
    fun readDocument(context: Context, song: Song): LyricDocument? {
        resolveDocumentPath(context, song)?.let { path ->
            readDocumentAtPath(context, path)?.let { return it }
        }
        // 应用私有兜底：分区存储下写不进音频同目录时的落点（见 [saveDocument]）
        privateDocumentPath(context, song)?.let { path ->
            readDocumentAtPath(context, path)?.let { return it }
        }
        song.lrcPath?.let { path ->
            if (!isMetadataMarker(path)) {
                readDocumentAtPath(context, path)?.let { return it }
            }
        }
        if (MediaPath.isStream(song.path)) {
            onlineFile(context, song, EXT_MULTI_TRACK).takeIf { it.exists() }?.let { file ->
                readDocumentAtPath(context, file.absolutePath)?.let { return it }
            }
        }
        resolveSidecarPath(context, song)?.let { path ->
            readDocumentAtPath(context, path)?.let { return it }
        }
        return null
    }

    /**
     * 写多轨文档，**总是**落到 `.lrcx`。
     *
     * 联网取到的东西一律走这里：用户同目录下的 `.lrc` 即使存在也不会被覆盖，
     * 所以「重新联网获取」不会毁掉用户自己整理过的歌词文件。
     */
    fun saveDocument(context: Context, song: Song, document: LyricDocument): String? {
        if (document.lines.isEmpty()) return null
        val text = LrcParser.serialize(document)
        // 先试可见位置（音频同目录 `.lrcx` / SAF 树 / 在线缓存）；Android 10+ 分区存储
        // 下音频目录往往不可写，失败就落到应用私有目录，歌词照样落盘、重开仍在。
        return writeText(context, song, text, EXT_MULTI_TRACK)
            ?: saveToPrivate(context, song, text)
    }

    // ---------------------------------------------------------------- 删除 / 迁移

    /**
     * 删除 **本 App 生成的** 歌词文件。
     *
     * 只清 `.lrcx` 与在线缓存。用户自己放进音频同目录的 `.lrc` **绝不在这里删** ——
     * 那是用户的数据，误删不可恢复（旧实现会删，导致「重新联网获取」把用户手写的歌词弄丢）。
     * 真要连 `.lrc` 一起删，走带二次确认的删除流程，见 [LocalMediaDeleter]。
     */
    fun deleteGenerated(context: Context, song: Song) {
        privateDocumentFile(context, song).delete()
        if (MediaPath.isStream(song.path)) {
            onlineFile(context, song, LRC).delete()
            onlineFile(context, song, EXT_MULTI_TRACK).delete()
            return
        }
        // `song.lrcPath` 通常指向扫描时找到的 `.lrc`，只有当它确实指向 `.lrcx` 时才删。
        song.lrcPath
            ?.takeIf { !isMetadataMarker(it) && it.endsWith(".$EXT_MULTI_TRACK") }
            ?.let { deleteAtPath(context, it) }
        resolveDocumentPath(context, song)?.let { deleteAtPath(context, it) }
    }

    /** 这首歌有没有任何歌词文件（含用户手放的 `.lrc`）。删除确认框据此决定要不要问「一并删歌词」。 */
    fun hasAny(context: Context, song: Song): Boolean {
        if (isMetadataMarker(song.lrcPath.orEmpty())) return false
        if (!song.lrcPath.isNullOrBlank() && pathExists(context, song.lrcPath!!)) return true
        if (MediaPath.isStream(song.path)) {
            return onlineFile(context, song, EXT_MULTI_TRACK).exists() ||
                onlineFile(context, song, LRC).exists()
        }
        if (resolveSidecarPath(context, song) != null) return true
        if (privateDocumentFile(context, song).isFile) return true
        return resolveDocumentPath(context, song) != null
    }

    private fun pathExists(context: Context, path: String): Boolean =
        if (path.startsWith("content://")) {
            DocumentFile.fromSingleUri(context, Uri.parse(path))?.exists() == true
        } else {
            File(path).exists()
        }

    /**
     * 删除这首歌的**全部**歌词文件，包括用户自己放的 `.lrc`。
     *
     * 只有「用户显式要求连歌词一起删」时才允许调这里。删除不可恢复，调用方必须
     * 先弹二次确认，并把 [lyricFileNames] 给的文件名原样列出来，让用户知道自己删了什么。
     *
     * @return 实际删掉的文件个数（0 = 这首歌本来就没有歌词文件）。
     */
    fun deleteAllLyrics(context: Context, song: Song): Int {
        var removed = 0
        if (MediaPath.isStream(song.path)) {
            if (onlineFile(context, song, LRC).delete()) removed++
            if (onlineFile(context, song, EXT_MULTI_TRACK).delete()) removed++
            if (privateDocumentFile(context, song).delete()) removed++
            return removed
        }
        // 用 Set 去重：`song.lrcPath` 通常就等于同名 `.lrc`，不去重会重复删、重复计数。
        lyricTargets(context, song).forEach { if (deleteAtPath(context, it)) removed++ }
        return removed
    }

    /** [deleteAllLyrics] 会删掉哪些文件（只给名字，路径不暴露给用户）。 */
    fun lyricFileNames(context: Context, song: Song): List<String> {
        if (MediaPath.isStream(song.path)) {
            return listOf(onlineFile(context, song, LRC), onlineFile(context, song, EXT_MULTI_TRACK))
                .filter { it.exists() }
                .map { it.name }
        }
        val privatePath = privateDocumentFile(context, song).absolutePath
        return lyricTargets(context, song).mapNotNull { path ->
            if (path == privatePath) {
                // 私有文件本体是路径哈希，列给用户看没有意义；用歌名标示是应用内保存的那份
                song.title.takeIf { it.isNotBlank() }?.let { "$it.$EXT_MULTI_TRACK" }
                    ?: File(path).name
            } else {
                displayName(context, path)
            }
        }
    }

    private fun lyricTargets(context: Context, song: Song): Set<String> {
        val targets = LinkedHashSet<String>()
        song.lrcPath?.takeIf { !isMetadataMarker(it) }?.let(targets::add)
        resolveSidecarPath(context, song)?.let(targets::add)
        resolveDocumentPath(context, song)?.let(targets::add)
        privateDocumentFile(context, song).takeIf { it.isFile }?.let { targets.add(it.absolutePath) }
        return targets
    }

    private fun displayName(context: Context, path: String): String? =
        if (path.startsWith("content://")) {
            DocumentFile.fromSingleUri(context, Uri.parse(path))?.name
        } else {
            File(path).name.takeIf { File(path).exists() }
        }

    fun migrateLegacyCache(context: Context, song: Song, cacheDir: File): String? {
        val cache = legacyCacheFile(cacheDir, song)
        if (!cache.exists() || cache.length() == 0L) return null
        val text = runCatching { cache.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val saved = save(context, song, text) ?: return null
        cache.delete()
        return saved
    }

    // ---------------------------------------------------------------- 路径解析

    /**
     * 与 [readDocument] 同顺序，返回**实际会读到**的那份多轨歌词文件路径（都不存在返回 null）。
     *
     * `SongMetadataLoader.loadLyrics` 用它把路径回报给调用方，不能再用「优先 song.lrcPath」
     * 那套旧写法 —— 私有兜底命中时 `song.lrcPath` 可能还是空或指向一份旧的 `.lrc`。
     */
    fun resolveExistingDocumentPath(context: Context, song: Song): String? {
        resolveDocumentPath(context, song)?.let { return it }
        privateDocumentPath(context, song)?.let { return it }
        if (MediaPath.isStream(song.path)) {
            onlineFile(context, song, EXT_MULTI_TRACK).takeIf { it.exists() }?.let { return it.absolutePath }
        }
        song.lrcPath?.takeIf { !isMetadataMarker(it) && pathExists(context, it) }?.let { return it }
        return resolveSidecarPath(context, song)
    }

    /** 应用私有兜底歌词文件（`filesDir/song_lyrics/<路径哈希>.lrcx`）。 */
    fun privateDocumentFile(context: Context, song: Song): File =
        File(privateLyricDir(context.applicationContext.filesDir), "${privateLyricKey(song.path)}.$EXT_MULTI_TRACK")

    /** 私有兜底歌词存在时返回绝对路径。 */
    fun privateDocumentPath(context: Context, song: Song): String? =
        privateDocumentFile(context, song).takeIf { it.isFile && it.length() > 0L }?.absolutePath

    /** 私有兜底只按曲目路径取键：改了标题/歌手之后同一条记录仍然对得上。 */
    internal fun privateLyricKey(songPath: String): String {
        val digest = MessageDigest.getInstance("MD5")
        val bytes = digest.digest(songPath.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** `filesDir/song_lyrics`。 */
    internal fun privateLyricDir(filesDir: File): File = File(filesDir, PRIVATE_DIR)

    fun resolveSidecarPath(context: Context, song: Song): String? {
        if (MediaPath.isStream(song.path)) return null
        if (song.path.startsWith("content://")) {
            return resolveDocumentSidecar(context, song.path, LRC)
        }
        val path = fileSidecarPath(song.path, LRC)
        return path.takeIf { File(it).exists() }
    }

    /** 同名 `.lrcx` 的路径（存在才返回）。 */
    fun resolveDocumentPath(context: Context, song: Song): String? {
        if (MediaPath.isStream(song.path)) return null
        if (song.path.startsWith("content://")) {
            return resolveDocumentSidecar(context, song.path, EXT_MULTI_TRACK)
        }
        val path = fileSidecarPath(song.path, EXT_MULTI_TRACK)
        return path.takeIf { File(it).exists() }
    }

    // ---------------------------------------------------------------- 内部实现

    private const val LRC = "lrc"

    private fun isMetadataMarker(path: String): Boolean =
        path.startsWith("pic:") || path.startsWith("favicon:") || path.startsWith("desc:")

    private fun onlineFile(context: Context, song: Song, ext: String): File =
        File(File(context.cacheDir, "lyrics"), "${songKey(song)}.$ext")

    private fun fileSidecarPath(audioPath: String, ext: String): String =
        "${audioPath.substringBeforeLast('.')}.$ext"

    private fun readAtPath(context: Context, path: String): List<LrcLine>? =
        readTextAtPath(context, path)?.let { LrcParser.parseContent(it) }?.takeIf { it.isNotEmpty() }

    private fun readDocumentAtPath(context: Context, path: String): LyricDocument? =
        readTextAtPath(context, path)?.let { LrcParser.parseDocument(it) }?.takeIf { it.lines.isNotEmpty() }

    private fun readTextAtPath(context: Context, path: String): String? {
        return if (path.startsWith("content://")) {
            runCatching {
                context.contentResolver.openInputStream(Uri.parse(path))?.use { stream ->
                    stream.reader().readText()
                }
            }.getOrNull()?.takeIf { it.isNotBlank() }
        } else {
            runCatching { File(path).readText() }.getOrNull()?.takeIf { it.isNotBlank() }
        }
    }

    /** 按载体分派写入：在线缓存 → SAF 目录 → 文件同目录。 */
    private fun writeText(context: Context, song: Song, text: String, ext: String): String? {
        if (song.path.startsWith("content://")) {
            return saveToDocumentTree(context, song, text, ext)
        }
        if (MediaPath.isStream(song.path)) {
            return saveToOnlineCache(context, song, text, ext)
        }
        return saveToFileSidecar(song.path, text, ext)
    }

    private fun saveToOnlineCache(context: Context, song: Song, text: String, ext: String): String? {
        val file = onlineFile(context, song, ext)
        return runCatching {
            file.parentFile?.mkdirs()
            file.writeText(text, Charsets.UTF_8)
            file.absolutePath
        }.getOrNull()
    }

    private fun saveToFileSidecar(audioPath: String, text: String, ext: String): String? {
        val path = fileSidecarPath(audioPath, ext)
        return if (writeFileAtomically(File(path), text)) path else null
    }

    /** 写到应用私有目录（分区存储下音频同目录写不进时的兜底）。 */
    private fun saveToPrivate(context: Context, song: Song, text: String): String? {
        val file = privateDocumentFile(context, song)
        return if (writeFileAtomically(file, text)) file.absolutePath else null
    }

    /**
     * 原子写文本：先写同目录 `.tmp` 再改名，中途被杀不会留下半截歌词。
     *
     * 目标已存在时先直接改名替换；个别文件系统不支持覆盖改名，再退成「删旧 + 改名」。
     * 纯 `java.io.File`，单测可直接验证。
     */
    internal fun writeFileAtomically(file: File, text: String): Boolean = runCatching {
        val parent = file.parentFile ?: return@runCatching false
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return@runCatching false
        val tmp = File(parent, "${file.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (tmp.renameTo(file)) return@runCatching true
        if (file.exists() && !file.delete()) {
            tmp.delete()
            return@runCatching false
        }
        tmp.renameTo(file).also { ok -> if (!ok) tmp.delete() }
    }.getOrDefault(false)

    private fun saveToDocumentTree(context: Context, song: Song, text: String, ext: String): String? {
        val audioDoc = DocumentFile.fromSingleUri(context, Uri.parse(song.path)) ?: return null
        val parent = audioDoc.parentFile ?: return null
        val baseName = audioDoc.name?.substringBeforeLast('.') ?: return null
        val fileName = "$baseName.$ext"
        parent.findFile(fileName)?.delete()
        val doc = parent.createFile("text/plain", fileName)
            ?: parent.createFile("application/octet-stream", fileName)
            ?: return null
        return runCatching {
            context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
            } ?: return null
            doc.uri.toString()
        }.getOrNull()
    }

    private fun resolveDocumentSidecar(context: Context, audioUri: String, ext: String): String? {
        val audioDoc = DocumentFile.fromSingleUri(context, Uri.parse(audioUri)) ?: return null
        val parent = audioDoc.parentFile ?: return null
        val baseName = audioDoc.name?.substringBeforeLast('.') ?: return null
        val doc = parent.findFile("$baseName.$ext") ?: return null
        return doc.uri.takeIf { doc.exists() }?.toString()
    }

    private fun deleteAtPath(context: Context, path: String): Boolean =
        if (path.startsWith("content://")) {
            DocumentFile.fromSingleUri(context, Uri.parse(path))?.delete() == true
        } else {
            File(path).delete()
        }

    private fun legacyCacheFile(cacheDir: File, song: Song): File =
        File(File(cacheDir, "lyrics"), "${songKey(song)}.lrc")

    fun deleteLegacyCache(cacheDir: File, song: Song) {
        legacyCacheFile(cacheDir, song).delete()
    }

    private fun songKey(song: Song): String {
        val digest = MessageDigest.getInstance("MD5")
        val bytes = digest.digest("${song.path}|${song.title}|${song.artist}".toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

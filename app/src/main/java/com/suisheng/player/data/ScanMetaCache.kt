package com.suisheng.player.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 扫描元数据缓存（6.3.1）：记每个文件的「大小 + 修改时间 → 时长 + 专辑」。
 *
 * 目录 / SAF 扫描原先对每个文件都要开一次 `MediaMetadataRetriever`；U 盘硬盘上几千首
 * 要几十秒到几分钟。文件没变时直接复用上次结果，只给新增/变更的文件读元数据。
 */
internal class ScanMetaCache(context: Context) {

    private val file = File(context.applicationContext.filesDir, "scan_meta.json")
    private val entries = HashMap<String, Entry>()
    private val touched = HashSet<String>()
    private var dirty = false

    data class Entry(val size: Long, val mtime: Long, val durationMs: Long, val album: String)

    init {
        load()
    }

    fun lookup(path: String, size: Long, mtime: Long): Pair<Long, String>? {
        if (size <= 0L || mtime <= 0L) return null
        val entry = entries[path] ?: return null
        if (entry.size != size || entry.mtime != mtime) return null
        touched.add(path)
        return entry.durationMs to entry.album
    }

    fun put(path: String, size: Long, mtime: Long, durationMs: Long, album: String) {
        touched.add(path)
        if (size <= 0L || mtime <= 0L) {
            if (entries.remove(path) != null) dirty = true
            return
        }
        val old = entries[path]
        if (old != null && old.size == size && old.mtime == mtime &&
            old.durationMs == durationMs && old.album == album
        ) {
            return
        }
        entries[path] = Entry(size, mtime, durationMs, album)
        dirty = true
    }

    /** 完整扫描后只保留本次见到的条目，避免长期累积；不完整扫描只合并不清理。 */
    fun save(complete: Boolean) {
        if (complete) {
            val keep = entries.filterKeys { it in touched }
            if (keep.size != entries.size) dirty = true
            entries.clear()
            entries.putAll(keep)
        }
        if (!dirty) return
        runCatching {
            val root = JSONObject()
            root.put("version", 1)
            val map = JSONObject()
            entries.forEach { (path, entry) ->
                map.put(
                    path,
                    JSONObject().apply {
                        put("size", entry.size)
                        put("mtime", entry.mtime)
                        put("duration", entry.durationMs)
                        put("album", entry.album)
                    }
                )
            }
            root.put("entries", map)
            file.writeText(root.toString())
            dirty = false
        }
    }

    private fun load() {
        runCatching {
            if (!file.exists()) return
            val root = JSONObject(file.readText())
            val map = root.optJSONObject("entries") ?: return
            val names = map.keys()
            while (names.hasNext()) {
                val path = names.next()
                val item = map.optJSONObject(path) ?: continue
                val size = item.optLong("size", 0L)
                val mtime = item.optLong("mtime", 0L)
                if (size <= 0L || mtime <= 0L) continue
                entries[path] = Entry(
                    size = size,
                    mtime = mtime,
                    durationMs = item.optLong("duration", 0L),
                    album = item.optString("album", ""),
                )
            }
        }
    }
}

package com.suisheng.player.data

import android.os.Environment
import java.io.File
import java.net.URLDecoder

/**
 * 把歌曲路径 / SAF 树 URI 归到所属存储卷（6.3.1）。
 *
 * 车机上歌曲大多在 U 盘（`/storage/XXXX-XXXX/...` 或对应的 SAF 树 URI）。
 * 开机后卷的挂载时间不可预测：用它判断「上次那首所在的存储现在到底是不是还没准备好」，
 * 好把「存储没就绪」和「文件真被删了」分开，避免过早清空上次播放记录。
 */
object StorageVolumePaths {

    const val PRIMARY_ROOT = "/storage/emulated/0"

    /** 可移动存储卷 id 的形态（如 `1A2B-3C4D`）。 */
    private val EXTERNAL_VOLUME_ID = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")

    fun isStreamPath(path: String?): Boolean {
        val p = path?.trim().orEmpty()
        return p.startsWith("http://") || p.startsWith("https://") ||
            p.startsWith("online://") || p.startsWith("radio://") || p.startsWith("podcast://")
    }

    /**
     * 返回该路径所属存储卷的根目录；无法判断（在线地址、非外部存储卷、虚拟 SAF 卷）返回 null。
     */
    fun volumeRootFor(path: String?): String? {
        val raw = path?.trim().orEmpty()
        if (raw.isEmpty() || isStreamPath(raw)) return null
        if (raw.startsWith("content://")) return safVolumeRoot(raw)
        val clean = raw.substringBefore('?')
        return when {
            clean == "/sdcard" || clean.startsWith("/sdcard/") -> PRIMARY_ROOT
            clean.startsWith("/storage/emulated/") || clean.startsWith("/storage/self/primary") -> PRIMARY_ROOT
            clean.startsWith("/storage/") -> {
                val volume = clean.removePrefix("/storage/").substringBefore('/')
                when {
                    volume.isEmpty() -> null
                    volume == "emulated" -> PRIMARY_ROOT
                    else -> "/storage/$volume"
                }
            }
            clean.startsWith("/mnt/media_rw/") -> {
                val volume = clean.removePrefix("/mnt/media_rw/").substringBefore('/')
                if (volume.isEmpty()) null else "/storage/$volume"
            }
            else -> null
        }
    }

    private fun safVolumeRoot(uri: String): String? {
        val marker = when {
            uri.contains("/tree/") -> "/tree/"
            uri.contains("/document/") -> "/document/"
            else -> return null
        }
        val encoded = uri.substringAfter(marker).substringBefore('/').substringBefore('?')
        val decoded = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded)
        val volume = decoded.substringBefore(':', "")
        if (volume.isEmpty()) return null
        return when {
            volume == "primary" -> PRIMARY_ROOT
            EXTERNAL_VOLUME_ID.matches(volume) -> "/storage/$volume"
            // home: 等 DocumentsUI 虚拟卷没有对应挂载点，按「无需等待」处理
            else -> null
        }
    }
}

/** 一次扫描的完整性判定：有任一扫描根所在卷尚未挂载 → 结果视为不完整。 */
object ScanCompleteness {

    fun missingRoots(
        scanPaths: List<String>,
        treeUris: List<String>,
        isVolumeMounted: (String) -> Boolean,
    ): List<String> {
        val roots = LinkedHashSet<String>()
        scanPaths.forEach { path -> StorageVolumePaths.volumeRootFor(path)?.let { roots.add(it) } }
        treeUris.forEach { uri -> StorageVolumePaths.volumeRootFor(uri)?.let { roots.add(it) } }
        return roots.filter { root -> !isVolumeMounted(root) }
    }
}

/**
 * 当前存储是否已就绪。判断口径刻意保守：拿不准时返回「就绪」，
 * 宁可多等一轮读文件，也不要把还在挂载中的 U 盘误判成未就绪而一直不清。
 */
class StorageReadiness {

    fun isVolumeMounted(root: String): Boolean {
        val state = runCatching {
            Environment.getExternalStorageState(File(root))
        }.getOrDefault(Environment.MEDIA_UNKNOWN)
        if (state == Environment.MEDIA_MOUNTED ||
            state == Environment.MEDIA_MOUNTED_READ_ONLY
        ) {
            return true
        }
        if (state == Environment.MEDIA_UNKNOWN) {
            // 部分车机 ROM 的 StorageManager 不认识外置卷路径，退回目录探活
            return runCatching { File(root).exists() && File(root).canRead() }.getOrDefault(false)
        }
        return false
    }

    /** 上次那首歌当前能不能读：存储卷已挂载且文件存在。 */
    fun songPathReady(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        if (StorageVolumePaths.isStreamPath(path)) return true
        if (path.startsWith("content://")) {
            val root = StorageVolumePaths.volumeRootFor(path) ?: return true
            return isVolumeMounted(root)
        }
        val root = StorageVolumePaths.volumeRootFor(path)
        if (root != null && !isVolumeMounted(root)) return false
        return runCatching { File(path).isFile }.getOrDefault(false)
    }
}

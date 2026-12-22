package com.suisheng.player.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * 在线封面异步加载（6.2）：榜单 / 歌单 / 平台歌单 / 我的歌单的封面 URL 都是网络图。
 *
 * 项目不引第三方图片库：内存 LRU（按字节算 8MB）+ 守护线程下载 + 控件 `tag` 校验防复用错位。
 * 失败一律静默保留占位图（不弹错、不阻塞列表）。解码后的 Bitmap 由 LRU 持有，
 * 被淘汰时换图不主动 recycle，避免 ImageView 还画着旧图时崩溃。
 */
object OnlineCoverLoader {
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val PLACEHOLDER_RES = com.suisheng.player.R.drawable.ic_play

    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(view: ImageView, url: String?) {
        val key = url?.trim()?.takeIf { it.startsWith("http") }
        view.tag = key.orEmpty()
        if (key == null) {
            view.setImageResource(PLACEHOLDER_RES)
            return
        }
        val cached = cache.get(key)
        if (cached != null && !cached.isRecycled) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageResource(PLACEHOLDER_RES)
        thread(start = true, isDaemon = true, name = "online-cover") {
            val bitmap = runCatching { download(key) }.getOrNull() ?: return@thread
            if (bitmap.isRecycled) return@thread
            cache.put(key, bitmap)
            view.post {
                if (view.tag == key && !bitmap.isRecycled) {
                    view.setImageBitmap(bitmap)
                }
            }
        }
    }

    private fun download(url: String): Bitmap? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Referer", "https://music.163.com/")
        }
        return try {
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            connection.disconnect()
        }
    }
}

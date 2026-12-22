package com.suisheng.player.data.music

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 平台直连适配器共用的极简 HTTP 工具。
 *
 * 只做「发请求 → 拿到状态码 / 文本 / 响应头」这一件事，**不抛异常**（断网、超时、DNS
 * 失败一律返回 null），让上层能把「失败」与「没结果」分开处理。
 *
 * 用 `HttpURLConnection` 而不是 OkHttp：工程零新增依赖，且这些接口都是普通 HTTP GET/POST。
 */
internal object Net {

    const val UA =
        "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    class Response(
        val code: Int,
        val body: String,
        /** 响应头按 (name, value) 平铺，保持出现顺序（Set-Cookie 取用需要）。 */
        val headers: List<Pair<String, String>>,
    )

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 8_000,
        readTimeoutMs: Int = 12_000,
    ): Response? = request("GET", url, null, null, headers, connectTimeoutMs, readTimeoutMs)

    fun post(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        contentType: String = "application/x-www-form-urlencoded",
        connectTimeoutMs: Int = 8_000,
        readTimeoutMs: Int = 12_000,
    ): Response? = request("POST", url, body.toByteArray(Charsets.UTF_8), contentType, headers, connectTimeoutMs, readTimeoutMs)

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * 拉取二进制（封面图等），超过 [maxBytes] 直接放弃，防异常大响应把内存吃光。
     *
     * 不抛异常：任何失败返回 null。
     */
    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 8_000,
        readTimeoutMs: Int = 12_000,
        maxBytes: Int = 4 * 1024 * 1024,
    ): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            if (connection.responseCode !in 200..299) return null
            val length = connection.contentLengthLong
            if (length > maxBytes) return null
            connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun request(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Response? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = method
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                    if (contentType != null) setRequestProperty("Content-Type", contentType)
                    outputStream.use { it.write(body) }
                }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                val out = ByteArrayOutputStream()
                input.copyTo(out)
                out.toByteArray().toString(Charsets.UTF_8)
            }.orEmpty()
            val responseHeaders = ArrayList<Pair<String, String>>()
            connection.headerFields?.forEach { (name, values) ->
                if (name != null && values != null) {
                    values.forEach { value -> responseHeaders.add(name to value) }
                }
            }
            Response(code, text, responseHeaders)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}

package com.suisheng.player.data.auth

import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale

/**
 * 一次性配对码的判定规则（纯逻辑，可单测）。
 *
 * 规则：6 位数字；**一次性**（成功一次即作废）；**5 分钟过期**。
 * 车机上把码显示大、手机上照抄输入，就是为了挡住同网段里「随手点进来」的人。
 */
class PairingGate(
    val code: String,
    private val createdAtMs: Long,
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    private var used = false

    fun expiresAtMs(): Long = createdAtMs + ttlMs

    fun isExpired(nowMs: Long): Boolean = nowMs - createdAtMs > ttlMs

    /** 配对码正确、未过期、未用过时返回 true，并立刻作废。 */
    fun tryAccept(input: String, nowMs: Long): Boolean {
        if (used || isExpired(nowMs)) return false
        if (!input.trim().equals(code, ignoreCase = false)) return false
        used = true
        return true
    }

    companion object {
        const val DEFAULT_TTL_MS = 5 * 60_000L

        fun generateCode(random: SecureRandom = SecureRandom()): String =
            String.format(Locale.US, "%06d", random.nextInt(1_000_000))
    }
}

/**
 * 「局域网手机网页填写 Cookie」用的临时 HTTP 服务（6.1 备选登录路径）。
 *
 * ## 生命周期
 *
 * 只在登录面板的「手机填写」页显示期间存活：`start()` 打开，切回扫码页 / 关闭面板 /
 * 成功后立刻 `stop()`。页面提交的 Cookie 经 [onCookie] 回给面板（面板负责清洗、校验、保存），
 * 本类不落盘、不打印、不记录 Cookie。
 *
 * ## 安全分寸
 *
 * - 随机端口 + 6 位一次性配对码（[PairingGate]），**5 分钟过期**、成功一次即作废；
 * - 页面不引外部资源（无 CDN、无字体、无脚本），提交走同源表单 POST；
 * - 响应一律 `Cache-Control: no-store`；
 * - 扫码 / Cookie 两条路始终可用，手机网页只是「不想在车机上打字」时的备选。
 */
class LanCookieServer(private val onCookie: (String) -> Unit) {

    data class Session(val url: String, val pairingCode: String, val expiresAtMs: Long)

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var worker: Thread? = null

    /** 启动并返回「手机要打开的地址 + 配对码」；没有可用的局域网地址时返回 null。 */
    fun start(): Session? {
        stop()
        val ip = findLanIp() ?: return null
        val gate = PairingGate(PairingGate.generateCode(), System.currentTimeMillis())
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
        } catch (_: Exception) {
            return null
        }
        serverSocket = socket
        val port = socket.localPort
        val session = Session(
            url = "http://$ip:$port/",
            pairingCode = gate.code,
            expiresAtMs = gate.expiresAtMs(),
        )
        worker = Thread({ serveLoop(socket, gate) }, "suisheng-lan-cookie").apply {
            isDaemon = true
            start()
        }
        return session
    }

    fun stop() {
        val socket = serverSocket
        serverSocket = null
        runCatching { socket?.close() }
        worker?.interrupt()
        worker = null
    }

    private fun serveLoop(socket: ServerSocket, gate: PairingGate) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                break
            }
            runCatching {
                client.soTimeout = 8_000
                handleClient(client, gate)
            }
            runCatching { client.close() }
        }
    }

    private fun handleClient(client: Socket, gate: PairingGate) {
        val input = client.getInputStream()
        val head = readHead(input) ?: return
        val lines = head.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty()
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase(Locale.US)
        val path = parts[1].substringBefore('?')
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase(Locale.US)] = line.substring(idx + 1).trim()
        }
        val output = client.getOutputStream()

        if (method == "GET" && (path == "/" || path == "/index.html")) {
            respond(output, 200, pageForm())
            return
        }
        if (method == "POST" && path == "/submit") {
            val length = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 32_768) ?: 0
            val body = readExact(input, length)
            val form = parseForm(body)
            val code = form["code"].orEmpty()
            val cookie = form["cookie"].orEmpty()
            if (cookie.isBlank()) {
                respond(output, 400, pageMessage("没填登录信息", "请把复制的内容粘贴到输入框里再提交。"))
                return
            }
            if (!gate.tryAccept(code, System.currentTimeMillis())) {
                respond(
                    output,
                    403,
                    pageMessage(
                        "配对码不对或已失效",
                        "请核对车机屏幕上显示的 6 位配对码；配对码 5 分钟内有效，且只能用一次。",
                    ),
                )
                return
            }
            respond(
                output,
                200,
                pageMessage(
                    "已提交",
                    "请回到车机查看结果。现在可以关闭这个页面了。",
                ),
            )
            runCatching { onCookie(cookie) }
            return
        }
        respond(output, 404, pageMessage("页面不存在", "请重新扫描车机上的地址。"))
    }

    private fun readHead(input: InputStream): String? {
        val buffer = ArrayList<Byte>(512)
        while (buffer.size < MAX_HEAD_BYTES) {
            val b = input.read()
            if (b < 0) break
            buffer.add(b.toByte())
            val n = buffer.size
            if (n >= 4 &&
                buffer[n - 4] == '\r'.code.toByte() && buffer[n - 3] == '\n'.code.toByte() &&
                buffer[n - 2] == '\r'.code.toByte() && buffer[n - 1] == '\n'.code.toByte()
            ) {
                return String(buffer.toByteArray(), Charsets.UTF_8)
            }
        }
        return null
    }

    private fun readExact(input: InputStream, length: Int): String {
        if (length <= 0) return ""
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n < 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun parseForm(body: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (pair in body.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val key = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault("")
            val value = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault("")
            out[key] = value
        }
        return out
    }

    private fun respond(output: java.io.OutputStream, code: Int, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val head = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        runCatching {
            output.write(head.toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }
    }

    private fun pageForm(): String = """
        <!doctype html>
        <html lang="zh-CN"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>手机填写登录信息</title>
        <style>
        body{font-family:sans-serif;margin:0;padding:20px;background:#f6f6f3;color:#1b1b1f}
        h1{font-size:20px;margin:4px 0 12px}
        p{font-size:14px;line-height:1.6;color:#44474e}
        label{display:block;font-size:14px;margin:16px 0 6px}
        input,textarea{width:100%;box-sizing:border-box;font-size:16px;padding:12px;border:1px solid #9aa0a6;border-radius:8px;background:#fff;color:#1b1b1f}
        textarea{height:160px;resize:vertical}
        button{margin-top:16px;width:100%;padding:14px;font-size:17px;border:0;border-radius:8px;background:#6750a4;color:#fff}
        </style></head><body>
        <h1>手机填写登录信息</h1>
        <p>在车机上找到「配对码」，填在下面；再把手机上复制的 Cookie 粘贴到第二个框里。配对码 5 分钟内有效，只用一次。</p>
        <form method="post" action="/submit">
        <label for="code">配对码（车机屏幕上 6 位数字）</label>
        <input id="code" name="code" inputmode="numeric" autocomplete="off" maxlength="6" required>
        <label for="cookie">Cookie 内容</label>
        <textarea id="cookie" name="cookie" autocomplete="off" required></textarea>
        <button type="submit">提交</button>
        </form></body></html>
    """.trimIndent()

    private fun pageMessage(title: String, detail: String): String = """
        <!doctype html>
        <html lang="zh-CN"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>$title</title>
        <style>
        body{font-family:sans-serif;margin:0;padding:24px;background:#f6f6f3;color:#1b1b1f}
        h1{font-size:20px;margin:4px 0 12px}
        p{font-size:15px;line-height:1.6;color:#44474e}
        </style></head><body>
        <h1>$title</h1><p>$detail</p></body></html>
    """.trimIndent()

    private fun findLanIp(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            val candidates = ArrayList<String>()
            for (nif in Collections.list(interfaces)) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        addr.hostAddress?.let { candidates.add(it) }
                    }
                }
            }
            // 优先 192.168 / 10 段（多数车机热点），其余依次
            candidates.sortedBy { ip ->
                when {
                    ip.startsWith("192.168.") -> 0
                    ip.startsWith("10.") -> 1
                    else -> 2
                }
            }.firstOrNull()
        }.getOrNull()
    }

    companion object {
        private const val MAX_HEAD_BYTES = 16 * 1024
    }
}

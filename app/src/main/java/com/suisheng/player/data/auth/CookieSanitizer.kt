package com.suisheng.player.data.auth

/**
 * Cookie 文本清洗（纯逻辑，可单测）。
 *
 * 用户可能从浏览器开发者工具 / 抓包工具里复制整段 `Cookie:` 请求头，也可能把
 * `Set-Cookie` 那种带 `Path=/; Expires=...; HttpOnly` 属性的整段文本贴进来。
 * 这里统一成「`name=value; name2=value2`」的请求头格式：
 *
 * - 去掉 `Cookie:` 前缀、换行、制表符；
 * - 丢掉属性项（`Max-Age/Path/Expires/Domain/HttpOnly/Secure/...`）—— 它们不是 Cookie 值；
 * - 值里的 `=` 原样保留（Base64 常见），只按第一个 `=` 切分；
 * - 同名项后者覆盖前者（越靠后的越新）；
 * - 超过 8KB 或整理后为空视为无效输入。
 */
object CookieSanitizer {

    private const val MAX_LENGTH = 8_192
    private val ATTRIBUTE_NAMES = setOf(
        "max-age", "path", "expires", "domain", "httponly", "secure", "version",
        "samesite", "priority", "comment", "partitioned", "commenturl", "discard", "port",
    )

    fun sanitize(raw: String?): String? {
        if (raw == null) return null
        var text = raw.replace("\r", ";").replace("\n", ";").trim()
        if (text.isEmpty()) return null
        // 去掉可选的 "Cookie:" 前缀（只在冒号前确实是 cookie 这个词时）
        val colon = text.indexOf(':')
        if (colon in 1..16 && text.substring(0, colon).trim().equals("cookie", ignoreCase = true)) {
            text = text.substring(colon + 1)
        }
        val values = LinkedHashMap<String, String>()
        for (token in text.split(';')) {
            val t = token.trim()
            if (t.isEmpty()) continue
            val eq = t.indexOf('=')
            if (eq <= 0) continue
            val name = t.substring(0, eq).trim()
            val value = t.substring(eq + 1).trim()
            if (name.isEmpty() || name.length > 64) continue
            if (name.lowercase() in ATTRIBUTE_NAMES) continue
            if (name.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) continue
            if (value.any { it.code < 0x20 || it.code == 0x7F }) continue
            // 同名后者覆盖前者：先删再放，保持「最后出现的位置」也靠后
            values.remove(name)
            values[name] = value
        }
        if (values.isEmpty()) return null
        val joined = values.entries.joinToString("; ") { "${it.key}=${it.value}" }
        return joined.takeIf { it.length <= MAX_LENGTH }
    }

    /** 整理后的 Cookie 里是否带有非空的登录态项（如 `MUSIC_U=...`）。 */
    fun hasValue(cookie: String?, name: String): Boolean {
        if (cookie.isNullOrBlank()) return false
        return cookie.split(';').any { token ->
            val t = token.trim()
            t.startsWith("$name=") && t.substringAfter('=').isNotBlank()
        }
    }
}

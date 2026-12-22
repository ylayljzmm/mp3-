package com.suisheng.player.data.auth

import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.data.music.Net
import com.suisheng.player.data.music.PlatformProfile
import org.json.JSONObject
import java.util.UUID

/**
 * QQ 音乐登录客户端（6.3，微信扫码为主、Cookie 粘贴 / 手机填写为辅）。
 *
 * ## 为什么扫码走微信
 *
 * QQ 音乐账号可以挂在 QQ 号上，也可以挂在微信号上；但 QQ 号那条 `ptlogin2` 扫码通道
 * 现在会按请求形状被风控拦（第三方客户端直接 403，只有官方页面在 WebView 里跑才过得去），
 * 所以这里和参考实现一样，**只提供能用的微信扫码通道**：
 *
 * 1. 取码：`GET https://open.weixin.qq.com/connect/qrconnect?appid=wx48db31d50e334801&...`
 *    → 页面里带 `uuid`；二维码图片在 `https://open.weixin.qq.com/connect/qrcode/<uuid>`（JPEG）；
 * 2. 轮询：`GET https://lp.open.weixin.qq.com/connect/l/qrconnect?uuid=&_=`
 *    → `window.wx_errcode=408` 等待、`404` 已扫、`405` 成功（`wx_code`）、`402` 过期；
 * 3. 用 `wx_code` 调 `musicu.fcg` 的 `music.login.LoginServer / Login`（`strAppid` + `code`），
 *    从响应 Cookie 与 `req.data` 里收 `qm_keyst / qqmusic_key / uin` 等登录态；
 * 4. 校验：`musicu.fcg` 的 `music.UserInfo.userInfoServer / GetLoginUserInfo` 取昵称头像。
 *
 * Cookie 粘贴要求同时带 uin（`uin / wxuin / luin / euin ...`）与音乐 key（`qm_keyst / qqmusic_key / musickey`）。
 */
class QqAuthClient : PlatformAuthClient {

    override val platform: String = MusicSources.TENCENT

    override val supportsQr: Boolean = true

    override val scanHint: QrScanHint = QrScanHint.WECHAT

    // ------------------------------------------------------------------ 扫码（微信通道）

    override fun createQr(): QrSession? {
        val state = "suisheng-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"
        val url = WX_CONNECT_API + "?" + encodeParams(
            linkedMapOf(
                "appid" to WX_APP_ID,
                "redirect_uri" to WX_REDIRECT_URI,
                "response_type" to "code",
                "scope" to "snsapi_login",
                "state" to state,
                "href" to "https://y.qq.com/mediastyle/music_v17/src/css/popup_wechat.css#wechat_redirect",
            )
        )
        val resp = Net.get(url, mapOf("Referer" to "https://y.qq.com/", "User-Agent" to WINDOWS_UA)) ?: return null
        if (resp.code !in 200..299) return null
        val uuid = parseWxQrUuid(resp.body) ?: return null
        return QrSession(
            key = uuid,
            imageUrl = "https://open.weixin.qq.com/connect/qrcode/$uuid",
        )
    }

    override fun pollQr(key: String): QrPoll {
        val uuid = key.trim()
        if (uuid.isEmpty()) return QrPoll.Failed
        val url = WX_POLL_API + "?" + encodeParams(
            linkedMapOf("uuid" to uuid, "_" to System.currentTimeMillis().toString())
        )
        val resp = Net.get(
            url,
            mapOf("Referer" to WX_CONNECT_API, "User-Agent" to WINDOWS_UA),
        ) ?: return QrPoll.Failed
        if (resp.code !in 200..299) return QrPoll.Failed
        val poll = parseWxQrPoll(resp.body)
        return when (poll.code) {
            "405" -> {
                if (poll.wxCode.isEmpty()) {
                    QrPoll.Failed
                } else {
                    val cookie = exchangeWxCode(poll.wxCode)
                    if (cookie.isNullOrBlank()) QrPoll.Failed else QrPoll.Confirmed(cookie)
                }
            }
            "404" -> QrPoll.Scanned
            "402" -> QrPoll.Expired
            "408" -> QrPoll.Waiting
            else -> QrPoll.Failed
        }
    }

    /** 微信 `wx_code` 换 QQ 音乐登录态。逐个换登录域名重试（主站偶发限流）。 */
    private fun exchangeWxCode(wxCode: String): String? {
        val payload = JSONObject().apply {
            put(
                "comm",
                JSONObject().apply {
                    put("tmeAppID", "qqmusic")
                    put("tmeLoginType", 1)
                    put("g_tk", 5381)
                    put("platform", "yqq")
                    put("ct", 24)
                    put("cv", 0)
                }
            )
            put(
                "req",
                JSONObject().apply {
                    put("module", "music.login.LoginServer")
                    put("method", "Login")
                    put(
                        "param",
                        JSONObject().apply {
                            put("strAppid", WX_APP_ID)
                            put("code", wxCode)
                        }
                    )
                }
            )
        }.toString()
        for (endpoint in WX_LOGIN_ENDPOINTS) {
            val resp = Net.post(
                endpoint,
                payload,
                mapOf(
                    "Referer" to WX_REDIRECT_URI,
                    "Origin" to "https://y.qq.com",
                    "Accept" to "*/*",
                    "Cookie" to "login_type=2",
                    "User-Agent" to WINDOWS_UA,
                ),
                "application/json",
            ) ?: continue
            if (resp.code !in 200..299) continue
            val cookie = parseQqWxLoginResponse(resp.body, cookiesFromHeaders(resp.headers))
            if (cookie != null) return cookie
        }
        return null
    }

    // ------------------------------------------------------------------ Cookie 粘贴

    override fun loginWithCookie(raw: String): LoginOutcome {
        val clean = CookieSanitizer.sanitize(raw) ?: return LoginOutcome.Invalid
        val outcome = validateCookie(clean, allowFallback = false)
        return outcome
    }

    override fun confirmQrCookie(cookie: String): LoginOutcome {
        val clean = CookieSanitizer.sanitize(cookie) ?: return LoginOutcome.Invalid
        return validateCookie(clean, allowFallback = true)
    }

    private fun validateCookie(clean: String, allowFallback: Boolean): LoginOutcome {
        val map = parseCookieMap(clean)
        val uin = normalizeQqUin(map)
        val musicKey = qqMusicKey(map)
        if (uin.isEmpty() || musicKey.isEmpty()) return LoginOutcome.Invalid
        normalizeQqCookie(map)
        val cookie = joinCookieMap(map)
        val profile = fetchProfile(cookie, uin, musicKey) ?: run {
            if (!allowFallback) return LoginOutcome.Invalid
            PlatformProfile(userId = uin, nickname = "QQ音乐用户", avatarUrl = "")
        }
        return LoginOutcome.Ok(cookie, profile)
    }

    private fun fetchProfile(cookie: String, uin: String, musicKey: String): PlatformProfile? {
        val loginType = parseCookieMap(cookie)["tmeLoginType"]?.toIntOrNull()
            ?: if (musicKey.startsWith("W_X")) 1 else 2
        val comm = JSONObject().apply {
            put("ct", 11)
            put("cv", 14090008)
            put("v", 14090008)
            put("chid", "10003505")
            put("os_ver", "15")
            put("phonetype", "24122RKC7C")
            put("tmeAppID", "qqmusic")
            put("nettype", "NETWORK_WIFI")
            put("udid", "0")
            put("OpenUDID", "0")
            put("QIMEI36", "0")
            put("uin", uin)
            put("qq", uin)
            put("authst", musicKey)
            put("tmeLoginType", loginType)
        }
        val body = JSONObject().apply {
            put("comm", comm)
            put(
                "request",
                JSONObject().apply {
                    put("module", "music.UserInfo.userInfoServer")
                    put("method", "GetLoginUserInfo")
                    put("param", JSONObject())
                }
            )
        }.toString()
        val resp = Net.post(
            MUSICU_API,
            body,
            mapOf(
                "Referer" to "https://y.qq.com",
                "Cookie" to cookie,
                "User-Agent" to "QQMusic 14090008(android 15)",
            ),
            "application/json",
        ) ?: return null
        if (resp.code !in 200..299) return null
        return parseQqProfile(resp.body, uin)
    }

    companion object {
        private const val MUSICU_API = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        private const val WINDOWS_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        private const val WX_CONNECT_API = "https://open.weixin.qq.com/connect/qrconnect"
        private const val WX_POLL_API = "https://lp.open.weixin.qq.com/connect/l/qrconnect"
        private const val WX_APP_ID = "wx48db31d50e334801"
        private const val WX_REDIRECT_URI =
            "https://y.qq.com/portal/wx_redirect.html?login_type=2&surl=https://y.qq.com/"
        private val WX_LOGIN_ENDPOINTS = listOf(
            "https://u.y.qq.com/cgi-bin/musicu.fcg",
            "https://szu.y.qq.com/cgi-bin/musicu.fcg",
            "https://shu.y.qq.com/cgi-bin/musicu.fcg",
        )

        private fun encodeParams(params: Map<String, String>): String =
            params.entries.joinToString("&") { (k, v) -> "${Net.encode(k)}=${Net.encode(v)}" }
    }
}

// ---------------------------------------------------------------------- 纯解析（可单测）

/** 从微信扫码登录页里取 `uuid`；三种页面写法都认。 */
internal fun parseWxQrUuid(body: String): String? {
    val patterns = listOf(
        Regex("""connect/l/qrconnect\?uuid=([A-Za-z0-9_-]+)"""),
        Regex("""window\.QRLogin\.uuid\s*=\s*"([^"]+)""""),
        Regex("""/connect/qrcode/([A-Za-z0-9_-]+)"""),
    )
    for (pattern in patterns) {
        val value = pattern.find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (value.isNotEmpty()) return value
    }
    return null
}

internal data class WxQrPoll(val code: String = "", val wxCode: String = "")

/** 解析 `window.wx_errcode=408;window.wx_code='';` 形式的轮询响应。 */
internal fun parseWxQrPoll(body: String): WxQrPoll {
    val code = Regex("""wx_errcode\s*=\s*'?([0-9]+)'?""").find(body)?.groupValues?.getOrNull(1).orEmpty()
    val wxCode = Regex("""wx_code\s*=\s*["']([^"']*)["']""").find(body)?.groupValues?.getOrNull(1).orEmpty()
    return WxQrPoll(code = code.trim(), wxCode = wxCode.trim())
}

internal fun qqMusicKey(cookies: Map<String, String>): String = firstNonEmptyCookie(
    cookies["qm_keyst"],
    cookies["qqmusic_key"],
    cookies["musickey"],
    cookies["music_key"],
)

/** QQ 号：网页 uin 常见 `o123456` 形态，数字串去掉前导 0；`euin` 这类字符串原样保留。 */
internal fun normalizeQqUin(cookies: Map<String, String>): String {
    var uin = firstNonEmptyCookie(
        cookies["qm_str_musicid"],
        cookies["wxuin"],
        cookies["uin"],
        cookies["ptui_loginuin"],
        cookies["luin"],
        cookies["pt2gguin"],
        cookies["superuin"],
        cookies["p_uin"],
        cookies["musicid"],
        cookies["userid"],
        cookies["euin"],
    )
    if (uin.startsWith("o") && uin.length > 1 && uin.substring(1).all { it.isDigit() }) {
        uin = uin.substring(1)
    }
    return if (uin.isNotEmpty() && uin.all { it.isDigit() }) uin.trimStart('0').ifEmpty { "0" } else uin
}

/** 统一登录态 Cookie：补 uin，补 `qqmusic_key / qm_keyst` 两个别名。 */
internal fun normalizeQqCookie(cookies: MutableMap<String, String>) {
    if (cookies["uin"].isNullOrBlank()) {
        val uin = normalizeQqUin(cookies)
        if (uin.isNotEmpty()) cookies["uin"] = uin
    }
    val key = qqMusicKey(cookies)
    if (key.isNotEmpty()) {
        if (cookies["qqmusic_key"].isNullOrBlank()) cookies["qqmusic_key"] = key
        if (cookies["qm_keyst"].isNullOrBlank()) cookies["qm_keyst"] = key
    }
}

/**
 * 解析微信 `code` 换登录态的 `musicu.fcg` 响应：
 * `{"code":0,"req":{"code":0,"data":{...}}}`；成功返回规范化后的 Cookie 串，失败 null。
 */
internal fun parseQqWxLoginResponse(body: String, setCookies: Map<String, String>): String? {
    val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
    if (root.optInt("code", -1) != 0) return null
    val req = root.optJSONObject("req") ?: return null
    if (req.optInt("code", -1) != 0) return null
    val data = req.optJSONObject("data") ?: JSONObject()
    val cookies = LinkedHashMap<String, String>()
    for ((k, v) in setCookies) if (v.isNotBlank()) cookies[k] = v
    for ((k, v) in qqWxLoginDataCookies(data)) {
        if (cookies[k].isNullOrBlank()) cookies[k] = v
    }
    normalizeQqCookie(cookies)
    if (qqMusicKey(cookies).isEmpty()) return null
    return joinCookieMap(cookies)
}

/** `req.data` 里登录字段的多种命名统一成 Cookie 名。 */
internal fun qqWxLoginDataCookies(data: JSONObject): Map<String, String> {
    fun value(vararg keys: String): String {
        for (key in keys) {
            val raw = data.opt(key)
            val text = when (raw) {
                is String -> raw.trim()
                is Number -> if (raw.toDouble() > 0) raw.toLong().toString() else ""
                else -> ""
            }
            if (text.isNotEmpty()) return text
        }
        return ""
    }

    val result = LinkedHashMap<String, String>()
    val musicId = value("musicid", "musicId", "userid", "user_id", "uin")
    if (musicId.isNotEmpty()) result["musicid"] = musicId
    val musicKey = value("musickey", "music_key", "qqmusic_key", "qm_keyst", "strMusicKey")
    if (musicKey.isNotEmpty()) {
        result["musickey"] = musicKey
        result["qqmusic_key"] = musicKey
        result["qm_keyst"] = musicKey
    }
    val refreshKey = value("refresh_key", "refreshKey")
    if (refreshKey.isNotEmpty()) result["refresh_key"] = refreshKey
    val refreshToken = value("refresh_token", "refreshToken")
    if (refreshToken.isNotEmpty()) result["refresh_token"] = refreshToken
    val openId = value("openid", "openId", "wxopenid", "strOpenid")
    if (openId.isNotEmpty()) {
        result["openid"] = openId
        result["wxopenid"] = openId
    }
    val unionId = value("unionid", "unionId", "wxunionid", "strUnionid")
    if (unionId.isNotEmpty()) {
        result["unionid"] = unionId
        result["wxunionid"] = unionId
    }
    val accessToken = value("access_token", "accessToken", "wxaccess_token")
    if (accessToken.isNotEmpty()) result["wxaccess_token"] = accessToken
    return result
}

/** 解析 `GetLoginUserInfo` 响应：`request.data.info.nick / logo`。 */
internal fun parseQqProfile(body: String, uin: String): PlatformProfile? {
    val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
    if (root.optInt("code", -1) != 0) return null
    val request = root.optJSONObject("request") ?: return null
    if (request.optInt("code", -1) != 0) return null
    val data = request.optJSONObject("data") ?: return null
    val info = data.optJSONObject("info") ?: data
    val nickname = firstNonEmptyCookie(
        info.optString("nick"),
        info.optString("nickname"),
        info.optString("name"),
    )
    if (nickname.isEmpty()) return null
    val rawAvatar = firstNonEmptyCookie(info.optString("logo"), info.optString("headpic"), info.optString("avatarUrl"))
    val avatar = when {
        rawAvatar.startsWith("//") -> "https:$rawAvatar"
        rawAvatar.startsWith("http://") -> "https://" + rawAvatar.removePrefix("http://")
        else -> rawAvatar
    }
    return PlatformProfile(userId = uin, nickname = nickname, avatarUrl = avatar)
}

package com.suisheng.player.data.auth

import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.data.music.Net
import com.suisheng.player.data.music.PlatformProfile
import org.json.JSONObject
import java.security.SecureRandom

/**
 * 酷我音乐登录客户端（6.3：Cookie 登录；平台没有公开扫码接口，与参考实现一致只走 Cookie）。
 *
 * 校验方式：从 Cookie 里取 `uid`（也认 `userid / user_id`）与 `token / usertoken / kw_token`，
 * 调公开资料接口 `GET https://bd-api.kuwo.cn/api/ucenter/users/pub/<uid>`：
 * - 必须带 `devid`（16 位）与 `qimei36`（36 位）设备头，否则接口回 402 `request invalid`；
 * - 必须带随机 `X-Forwarded-For / X-Real-IP`，否则回 402；
 * - 响应 `code == 200` 且 `data.userInfo.nickname` 非空才算有效；`code != 200`（用户不存在 /
 *   已注销 / 凭据无效）一律判无效。
 *
 * Cookie 只在本机加密保存，不落盘在这层。
 */
class KuwoAuthClient : PlatformAuthClient {

    override val platform: String = MusicSources.KUWO

    override val supportsQr: Boolean = false

    override fun loginWithCookie(raw: String): LoginOutcome {
        val clean = CookieSanitizer.sanitize(raw) ?: return LoginOutcome.Invalid
        val jar = parseCookieMap(clean)
        val uid = firstNonEmptyCookie(jar["uid"], jar["userid"], jar["user_id"])
            .takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }
            ?: return LoginOutcome.Invalid
        val token = firstNonEmptyCookie(jar["token"], jar["usertoken"], jar["kw_token"])
        val headers = linkedMapOf(
            "channel" to "appstore",
            "plat" to "ip",
            "net" to "wifi",
            "brand" to "iPhone13,2",
            "api-ver" to "application/json",
            "svrver" to "11",
            "ver" to "3.5.2",
            "devid" to firstNonEmptyCookie(jar["devid"], randomHex(16)),
            "qimei36" to firstNonEmptyCookie(jar["qimei36"], randomHex(36)),
            "User-Agent" to "Dart/2.19 (dart:io)",
            "Referer" to "https://www.kuwo.cn/",
            "Cookie" to clean,
        )
        val ip = randomIp()
        headers["X-Forwarded-For"] = ip
        headers["X-Real-IP"] = ip
        val url = "https://bd-api.kuwo.cn/api/ucenter/users/pub/$uid" +
            "?fromUid=$uid&uid=$uid&token=${Net.encode(token)}"
        val resp = Net.get(url, headers) ?: return LoginOutcome.Invalid
        if (resp.code !in 200..299) return LoginOutcome.Invalid
        val profile = parseKuwoProfile(resp.body, uid) ?: return LoginOutcome.Invalid
        return LoginOutcome.Ok(clean, profile)
    }

    companion object {
        private val RANDOM = SecureRandom()

        private fun randomHex(length: Int): String {
            val chars = "0123456789abcdef"
            val bytes = ByteArray(length)
            RANDOM.nextBytes(bytes)
            return buildString(length) {
                for (b in bytes) append(chars[(b.toInt() and 0x0f) % chars.length])
            }
        }

        private fun randomIp(): String =
            "${1 + RANDOM.nextInt(223)}.${RANDOM.nextInt(256)}.${RANDOM.nextInt(256)}.${1 + RANDOM.nextInt(254)}"

        private fun normalizeKuwoImage(value: String): String {
            var raw = value.trim()
            if (raw.isEmpty()) return ""
            if (raw.startsWith("//")) raw = "https:$raw"
            if (raw.startsWith("http://")) raw = "https://" + raw.removePrefix("http://")
            if (!raw.startsWith("https://")) {
                raw = if (raw.startsWith("img")) "https://$raw" else "https://img1.kuwo.cn/star/albumcover/${raw.removePrefix("/")}"
            }
            return raw.replace("/120/", "/500/")
        }
    }
}

/** 解析酷我公开资料接口：`code == 200` 且 `data.userInfo.nickname` 非空才算有效。 */
internal fun parseKuwoProfile(body: String, uid: String): PlatformProfile? {
    val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
    if (root.optInt("code", -1) != 200) return null
    val data = root.optJSONObject("data") ?: return null
    val user = data.optJSONObject("userInfo") ?: return null
    val nickname = user.optString("nickname").trim()
    if (nickname.isEmpty()) return null
    var avatar = user.optString("headImg").trim()
    if (avatar.startsWith("//")) avatar = "https:$avatar"
    if (avatar.startsWith("http://")) avatar = "https://" + avatar.removePrefix("http://")
    if (avatar.startsWith("img")) avatar = "https://$avatar"
    return PlatformProfile(userId = uid, nickname = nickname, avatarUrl = avatar)
}

package com.suisheng.player.data.auth

import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.data.music.Net
import com.suisheng.player.data.music.PlatformProfile
import org.json.JSONObject
import java.net.URLDecoder

/**
 * 咪咕音乐登录客户端（6.3：Cookie 登录；平台没有公开扫码接口，与参考实现一致只走 Cookie）。
 *
 * 校验顺序（与参考实现相同）：
 * 1. 先看 Cookie 自带的账号字段：`migu_music_nickname`（URL 编码，最多解两层）与
 *    `migu_music_avatar`，有昵称即视为已登录；
 * 2. 没有昵称时调 `GET https://music.migu.cn/v3/api/user/getUserInfo?_=`（带 Cookie），
 *    `success == "true"` 且 `data.user.nickname` 非空才算有效；
 * 3. 两条都拿不到昵称一律判无效。
 *
 * 账号标识优先取 Cookie 里的 `migu_music_uid / uid / userid`，都没有时用昵称兜底
 * （本机账号列表只要求非空）。
 */
class MiguAuthClient : PlatformAuthClient {

    override val platform: String = MusicSources.MIGU

    override val supportsQr: Boolean = false

    override fun loginWithCookie(raw: String): LoginOutcome {
        val clean = CookieSanitizer.sanitize(raw) ?: return LoginOutcome.Invalid
        val jar = parseCookieMap(clean)
        var nickname = decodeMiguField(jar["migu_music_nickname"].orEmpty())
        var avatar = normalizeMiguAvatar(jar["migu_music_avatar"].orEmpty())
        if (nickname.isEmpty()) {
            val info = fetchUserInfo(clean) ?: return LoginOutcome.Invalid
            nickname = info.first
            if (avatar.isEmpty()) avatar = info.second
        }
        if (nickname.isEmpty()) return LoginOutcome.Invalid
        val uid = firstNonEmptyCookie(
            jar["migu_music_uid"],
            jar["uid"],
            jar["userid"],
            jar["user_id"],
            nickname,
        )
        return LoginOutcome.Ok(clean, PlatformProfile(userId = uid, nickname = nickname, avatarUrl = avatar))
    }

    private fun fetchUserInfo(cookie: String): Pair<String, String>? {
        val url = "https://music.migu.cn/v3/api/user/getUserInfo?_=${System.currentTimeMillis()}"
        val resp = Net.get(
            url,
            mapOf(
                "Referer" to "https://music.migu.cn/",
                "User-Agent" to MOBILE_UA,
                "Cookie" to cookie,
            ),
        ) ?: return null
        if (resp.code !in 200..299) return null
        return parseMiguUserInfo(resp.body)
    }

    companion object {
        private const val MOBILE_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 9_1 like Mac OS X) AppleWebKit/601.1.46 (KHTML, like Gecko) Version/9.0 Mobile/13B143 Safari/601.1"
    }
}

/** Cookie 字段解码：URL 编码最多解两层（`%25` → `%` → 原文），解不开保留原值。 */
internal fun decodeMiguField(value: String): String {
    var text = value.trim()
    repeat(2) {
        text = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)
    }
    return text
}

internal fun normalizeMiguAvatar(value: String): String {
    var url = decodeMiguField(value)
    if (url.startsWith("//")) url = "https:$url"
    if (url.startsWith("http://")) url = "https://" + url.removePrefix("http://")
    return url
}

/** 解析 `getUserInfo` 响应：`success == "true"` 时取 `data.user.nickname / avatar.midAvatar`。 */
internal fun parseMiguUserInfo(body: String): Pair<String, String>? {
    val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
    if (root.optString("success") != "true") return null
    val user = root.optJSONObject("data")?.optJSONObject("user") ?: return null
    val nickname = user.optString("nickname").trim()
    if (nickname.isEmpty()) return null
    val avatar = normalizeMiguAvatar(user.optJSONObject("avatar")?.optString("midAvatar").orEmpty())
    return nickname to avatar
}

package com.suisheng.player.data.auth

import com.suisheng.player.data.music.NeteaseSource
import com.suisheng.player.data.music.Net
import com.suisheng.player.data.music.PlatformProfile
import org.json.JSONObject

/**
 * 网易云音乐登录客户端（6.1：扫码为主，Cookie 粘贴为辅）。
 *
 * ## 实测过的接口
 *
 * - 生成二维码：`POST https://music.163.com/api/login/qrcode/unikey`（表单 `type=1`）
 *   → `{"code":200,"unikey":"<uuid>"}`；二维码内容为
 *   `https://music.163.com/login?codekey=<unikey>`（手机 App 扫码后识别这个链接）；
 * - 轮询：`GET https://music.163.com/api/login/qrcode/client/login?type=1&key=<unikey>`
 *   → `code`：`800` 过期、`801` 等待扫码、`802` 已扫待确认、`803` 登录成功
 *   （`cookie` 字段带整段登录态）；这是该平台公开 Web 端一直在用的流程；
 * - 校验 / 取账号信息：`GET https://music.163.com/api/nuser/account/get`（带 Cookie）
 *   → `profile.nickname / userId / avatarUrl`，Cookie 无效时 `profile` 为空。
 *
 * 本类不落盘、不缓存：凭据的保存与失效标记都在 [PlatformAccounts]。
 */
class NeteaseAuthClient {

    sealed interface QrPoll {
        object Waiting : QrPoll
        object Scanned : QrPoll
        data class Confirmed(val cookie: String) : QrPoll
        object Expired : QrPoll
        object Failed : QrPoll
    }

    sealed interface LoginOutcome {
        data class Ok(val cookie: String, val profile: PlatformProfile) : LoginOutcome
        object Invalid : LoginOutcome
    }

    /** 生成一个新的扫码 unikey；失败（断网 / 接口变动）返回 null。 */
    fun createQr(): String? {
        val resp = Net.post(
            "$BASE/api/login/qrcode/unikey",
            "type=1",
            mapOf("Referer" to REFERER),
        ) ?: return null
        if (resp.code !in 200..299) return null
        val json = runCatching { JSONObject(resp.body) }.getOrNull() ?: return null
        if (json.optInt("code", -1) != 200) return null
        return json.optString("unikey").trim().takeIf { it.isNotEmpty() }
    }

    /** 二维码里要画的内容。 */
    fun qrContent(unikey: String): String = "https://music.163.com/login?codekey=$unikey"

    fun pollQr(unikey: String): QrPoll {
        val url = "$BASE/api/login/qrcode/client/login?type=1&key=${Net.encode(unikey)}"
        val resp = Net.get(url, mapOf("Referer" to REFERER)) ?: return QrPoll.Failed
        if (resp.code !in 200..299) return QrPoll.Failed
        val json = runCatching { JSONObject(resp.body) }.getOrNull() ?: return QrPoll.Failed
        return when (json.optInt("code", -1)) {
            800 -> QrPoll.Expired
            801 -> QrPoll.Waiting
            802 -> QrPoll.Scanned
            803 -> {
                val raw = buildString {
                    val fromJson = json.optString("cookie")
                    if (fromJson.isNotBlank()) append(fromJson).append("; ")
                    // 兜底：部分节点只在 Set-Cookie 里回登录态
                    resp.headers.forEach { (name, value) ->
                        if (name.equals("Set-Cookie", ignoreCase = true)) append(value).append("; ")
                    }
                }
                val cookie = CookieSanitizer.sanitize(raw)
                if (cookie.isNullOrBlank()) QrPoll.Failed else QrPoll.Confirmed(cookie)
            }
            else -> QrPoll.Failed
        }
    }

    /** 扫码确认后：用拿到的 Cookie 换一次账号信息（顺带证明 Cookie 有效）。 */
    fun confirmCookie(cookie: String): LoginOutcome {
        val clean = CookieSanitizer.sanitize(cookie) ?: return LoginOutcome.Invalid
        val profile = NeteaseSource.fetchAccount(clean) ?: return LoginOutcome.Invalid
        return LoginOutcome.Ok(clean, profile)
    }

    /** 用户粘贴 Cookie：清洗后先校验再返回。 */
    fun loginWithCookie(rawCookie: String): LoginOutcome {
        val clean = CookieSanitizer.sanitize(rawCookie) ?: return LoginOutcome.Invalid
        if (clean.isEmpty()) return LoginOutcome.Invalid
        val profile = NeteaseSource.fetchAccount(clean) ?: return LoginOutcome.Invalid
        return LoginOutcome.Ok(clean, profile)
    }

    companion object {
        private const val BASE = "https://music.163.com"
        private const val REFERER = "https://music.163.com/"
    }
}

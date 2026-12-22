package com.suisheng.player.data.auth

import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.data.music.PlatformProfile

/**
 * 扫码登录轮询的统一结果（6.3）。
 *
 * 网易云 / 酷狗 / QQ 音乐（微信扫码）各有一条不同的扫码通道，但界面只关心这五种状态；
 * 具体平台的状态码到这里的映射在各客户端的纯解析函数里完成，可单测。
 */
sealed interface QrPoll {
    object Waiting : QrPoll
    object Scanned : QrPoll
    data class Confirmed(val cookie: String) : QrPoll
    object Expired : QrPoll
    object Failed : QrPoll
}

/** Cookie 登录 / 扫码确认后统一交给面板的登录结果。 */
sealed interface LoginOutcome {
    data class Ok(val cookie: String, val profile: PlatformProfile) : LoginOutcome
    object Invalid : LoginOutcome
}

/**
 * 一次扫码会话。三种展示形态：
 * - [content] 非空：把文本画成本机二维码（网易云、酷狗，扫码内容本身就是登录链接）；
 * - [imageUrl] 非空：平台直接给二维码图片，下载后显示（QQ 音乐的微信扫码）；
 * - 两者都为空：只用于给轮询带状态（不会发生，保留给异常兜底）。
 */
data class QrSession(
    val key: String,
    val content: String? = null,
    val imageUrl: String? = null,
)

/** 等待扫码时的提示口径：平台自家 App，还是微信。 */
enum class QrScanHint { PLATFORM_APP, WECHAT }

/**
 * 平台登录客户端的统一接口（6.3）。
 *
 * 能力矩阵（按实测可用路径）：
 * | 平台 | 扫码 | Cookie 粘贴 / 手机填写 |
 * |------|------|------------------------|
 * | 网易云 | 网易云 App 扫 unikey | 支持（`MUSIC_U` 校验） |
 * | 酷狗 | 酷狗 App 扫 `login-user.kugou.com` 二维码 | 支持（`token` + `userid` 校验） |
 * | QQ 音乐 | 微信扫码（`open.weixin.qq.com`，QQ 扫码通道被平台风控拦，未提供） | 支持（`qm_keyst` 校验） |
 * | 酷我 | 无（平台没有公开扫码接口） | 支持（`uid` + 公开资料接口校验） |
 * | 咪咕 | 无（平台没有公开扫码接口） | 支持（Cookie 字段 / 用户信息接口校验） |
 *
 * 所有实现都不落盘、不缓存凭据：校验 / 确认通过后把 Cookie 与资料交给
 * [PlatformAccounts] 加密保存；凭据只在内存里随面板生命周期存在。
 */
interface PlatformAuthClient {

    val platform: String

    /** 是否有可用的扫码通道；false 时登录面板直接进「粘贴 Cookie」页。 */
    val supportsQr: Boolean get() = true

    val scanHint: QrScanHint get() = QrScanHint.PLATFORM_APP

    /** 生成一张新二维码；断网 / 接口变动返回 null（界面给「重试」）。 */
    fun createQr(): QrSession? = null

    /** 轮询一次扫码状态。 */
    fun pollQr(key: String): QrPoll = QrPoll.Failed

    /** 扫码确认后拿到的 Cookie：再校验一次并取账号资料。 */
    fun confirmQrCookie(cookie: String): LoginOutcome = loginWithCookie(cookie)

    /** 粘贴 / 手机网页提交的 Cookie：清洗、校验并取账号资料。 */
    fun loginWithCookie(raw: String): LoginOutcome
}

/** 按平台 id 创建登录客户端；未知平台返回 null（界面不给入口）。 */
object PlatformAuthClients {

    fun clientFor(platform: String): PlatformAuthClient? = when (platform) {
        MusicSources.NETEASE -> NeteaseAuthClient()
        MusicSources.KUGOU -> KugouAuthClient()
        MusicSources.TENCENT -> QqAuthClient()
        MusicSources.KUWO -> KuwoAuthClient()
        MusicSources.MIGU -> MiguAuthClient()
        else -> null
    }
}

/** Cookie 文本拆成字段表（保留首次出现顺序，后出现的同名项覆盖前者）。 */
internal fun parseCookieMap(cookie: String?): LinkedHashMap<String, String> {
    val result = LinkedHashMap<String, String>()
    if (cookie.isNullOrBlank()) return result
    for (part in cookie.split(';')) {
        val trimmed = part.trim()
        if (trimmed.isEmpty()) continue
        val index = trimmed.indexOf('=')
        if (index <= 0) continue
        val name = trimmed.substring(0, index).trim()
        val value = trimmed.substring(index + 1).trim()
        if (name.isNotEmpty()) result[name] = value
    }
    return result
}

/** 字段表拼回 Cookie 请求头（按名字排序，输出稳定）。 */
internal fun joinCookieMap(cookies: Map<String, String>): String =
    cookies.entries
        .filter { it.key.isNotBlank() && it.value.isNotBlank() }
        .sortedBy { it.key }
        .joinToString("; ") { "${it.key}=${it.value}" }

/** 取第一个非空字段值。 */
internal fun firstNonEmptyCookie(vararg values: String?): String {
    for (value in values) {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isNotEmpty()) return trimmed
    }
    return ""
}

/** 从响应头里收 `Set-Cookie`：同名后者覆盖前者；删除型（空值 / Max-Age ≤ 0）不覆盖已有值。 */
internal fun cookiesFromHeaders(headers: List<Pair<String, String>>): LinkedHashMap<String, String> {
    val result = LinkedHashMap<String, String>()
    for ((name, raw) in headers) {
        if (!name.equals("Set-Cookie", ignoreCase = true)) continue
        val parts = raw.split(';')
        val pair = parts.firstOrNull()?.trim().orEmpty()
        val eq = pair.indexOf('=')
        if (eq <= 0) continue
        val cookieName = pair.substring(0, eq).trim()
        val cookieValue = pair.substring(eq + 1).trim()
        if (cookieName.isEmpty()) continue
        val removed = parts.drop(1).any { attr ->
            val attribute = attr.trim()
            when {
                attribute.startsWith("Max-Age=", ignoreCase = true) -> {
                    val seconds = attribute.substringAfter('=').trim().toLongOrNull()
                    seconds != null && seconds <= 0L
                }
                attribute.startsWith("Expires=", ignoreCase = true) -> {
                    val year = Regex("\\b(19|20)\\d{2}\\b").find(attribute)?.value?.toIntOrNull()
                    year != null && year <= 1970
                }
                else -> false
            }
        }
        if (removed || cookieValue.isEmpty()) {
            if (result[cookieName].isNullOrEmpty()) result[cookieName] = ""
        } else {
            result[cookieName] = cookieValue
        }
    }
    return result
}

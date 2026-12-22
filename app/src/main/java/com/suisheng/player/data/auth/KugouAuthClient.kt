package com.suisheng.player.data.auth

import android.util.Base64
import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.data.music.Net
import com.suisheng.player.data.music.PlatformProfile
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 酷狗音乐登录客户端（6.3，安卓版扫码通道）。
 *
 * ## 登录路径（同参考实现）
 *
 * 1. 生成二维码：`GET https://login-user.kugou.com/v2/qrcode`，带一份「登录设备身份」
 *    （`KUGOU_API_GUID / KUGOU_API_MID / KUGOU_API_MAC / KUGOU_API_DEV`）与客户端签名，
 *    返回 `data.qrcode`；二维码内容是
 *    `https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode=<qrcode>`；
 * 2. 轮询：`GET https://login-user.kugou.com/v2/get_userinfo_qrcode`，`data.status`
 *    `0/1` 等待、`2/3` 已扫码、`4` 成功（带回 `token` 与 `userid`）、`-1/5/6` 过期；
 * 3. 成功后把 `token/userid` 合并进第一步那份设备 Cookie，并尝试注册登录设备
 *    （`userservice.kugou.com/risk/v2/r_register_dev`，拿到 `dfid`；失败不影响登录）；
 * 4. 账号资料：`POST https://gateway.kugou.com/v3/get_my_info`（`p` 为 RSA 原始幂运算
 *    的小写 JSON 十六进制），`data.nickname / pic`；接口异常时扫码路径允许退回
 *    「酷狗用户」占位昵称，粘贴 Cookie 则要求校验通过才算登录。
 *
 * 设备身份在**一个客户端实例**内固定（面板打开期间 createQr 与每次轮询必须是同一台设备，
 * 否则服务端会把一次登录当成两台设备）。不落盘、不缓存账号凭据。
 */
class KugouAuthClient : PlatformAuthClient {

    override val platform: String = MusicSources.KUGOU

    override val supportsQr: Boolean = true

    private val device: MutableMap<String, String> = createDevice()

    // ------------------------------------------------------------------ 扫码

    override fun createQr(): QrSession? {
        val params = mapOf(
            "appid" to QR_APP_ID,
            "type" to "1",
            "plat" to "4",
            "qrcode_txt" to "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=$LITE_APP_ID&",
            "srcappid" to "2919",
        )
        val body = loginWebGet("https://login-user.kugou.com/v2/qrcode", params, device) ?: return null
        val key = parseKugouQrKey(body) ?: return null
        val content = "https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode=${Net.encode(key)}"
        return QrSession(key = key, content = content)
    }

    override fun pollQr(key: String): QrPoll {
        val qrKey = key.trim()
        if (qrKey.isEmpty()) return QrPoll.Failed
        val params = mapOf(
            "plat" to "4",
            "appid" to LITE_APP_ID,
            "srcappid" to "2919",
            "qrcode" to qrKey,
        )
        val body = loginWebGet("https://login-user.kugou.com/v2/get_userinfo_qrcode", params, device)
            ?: return QrPoll.Failed
        val state = parseKugouQrState(body) ?: return QrPoll.Failed
        return when (mapKugouQrStatus(state.status)) {
            "waiting" -> QrPoll.Waiting
            "scanned" -> QrPoll.Scanned
            "expired" -> QrPoll.Expired
            "success" -> {
                if (state.token.isEmpty() || !isValidUserId(state.userId)) {
                    QrPoll.Failed
                } else {
                    device["token"] = state.token
                    device["userid"] = state.userId
                    runCatching { registerLoginDevice(device) }
                    QrPoll.Confirmed(joinCookieMap(device))
                }
            }
            else -> QrPoll.Failed
        }
    }

    /** 扫码成功后的 Cookie 已经由平台确认；资料拉不到时用占位昵称，不把登录判失败。 */
    override fun confirmQrCookie(cookie: String): LoginOutcome {
        val clean = CookieSanitizer.sanitize(cookie) ?: return LoginOutcome.Invalid
        val jar = parseCookieMap(clean)
        val userId = jar["userid"].orEmpty()
        if (jar["token"].isNullOrBlank() || !isValidUserId(userId)) return LoginOutcome.Invalid
        val profile = fetchProfile(clean) ?: PlatformProfile(
            userId = userId,
            nickname = "酷狗用户",
            avatarUrl = "",
        )
        return LoginOutcome.Ok(clean, profile)
    }

    // ------------------------------------------------------------------ Cookie 粘贴

    override fun loginWithCookie(raw: String): LoginOutcome {
        val clean = CookieSanitizer.sanitize(raw) ?: return LoginOutcome.Invalid
        val jar = parseCookieMap(clean).toMutableMap()
        val userId = jar["userid"].orEmpty()
        if (jar["token"].isNullOrBlank() || !isValidUserId(userId)) return LoginOutcome.Invalid
        // 粘贴来的 Cookie 往往不带设备指纹：补上本次会话的设备字段，后续请求签名才有 mid 可用
        for ((name, value) in device) {
            if (jar[name].isNullOrBlank()) jar[name] = value
        }
        val merged = joinCookieMap(jar)
        val profile = fetchProfile(merged) ?: return LoginOutcome.Invalid
        return LoginOutcome.Ok(merged, profile)
    }

    // ------------------------------------------------------------------ 请求

    /** 扫码两步共用：设备字段 + 签名 + 安卓客户端请求头。 */
    private fun loginWebGet(url: String, extra: Map<String, String>, cookies: Map<String, String>): String? {
        val clientTime = nowSeconds()
        val params = LinkedHashMap<String, String>()
        params["dfid"] = firstNonEmptyCookie(cookies["dfid"], "-")
        params["mid"] = firstNonEmptyCookie(cookies["KUGOU_API_MID"], "-")
        params["uuid"] = "-"
        params["appid"] = LITE_APP_ID
        params["clientver"] = LITE_VER
        params["clienttime"] = clientTime
        params.putAll(extra)
        params["signature"] = signParams(params)
        val headers = androidHeaders(params["dfid"].orEmpty(), params["mid"].orEmpty(), clientTime) +
            mapOf(
                "Cookie" to joinCookieMap(cookies),
                "User-Agent" to ANDROID_UA,
            )
        val resp = Net.get("$url?${queryString(params)}", headers) ?: return null
        if (resp.code !in 200..299) return null
        return resp.body
    }

    private fun fetchProfile(cookie: String): PlatformProfile? {
        val jar = parseCookieMap(cookie)
        val token = jar["token"].orEmpty().trim()
        val userId = jar["userid"].orEmpty().trim()
        if (token.isEmpty() || !isValidUserId(userId)) return null
        val mid = firstNonEmptyCookie(jar["KUGOU_API_MID"], jar["kg_mid"], jar["mid"], "-")
        val dfid = firstNonEmptyCookie(jar["dfid"], jar["KUGOU_API_DFID"], jar["kg_dfid"], "-")
        val clientTime = System.currentTimeMillis() / 1000
        val p = rsaRawHex(
            JSONObject().apply {
                put("token", token)
                put("clienttime", clientTime)
            }.toString()
        )
        val bodyData = JSONObject().apply {
            put("visit_time", clientTime)
            put("usertype", 1)
            put("p", p)
            put("userid", userId.toLongOrNull() ?: 0L)
        }.toString()
        val params = linkedMapOf(
            "dfid" to dfid,
            "mid" to mid,
            "uuid" to "-",
            "appid" to LITE_APP_ID,
            "clientver" to LITE_VER,
            "clienttime" to clientTime.toString(),
            "token" to token,
            "userid" to userId,
            "plat" to "1",
        )
        val url = buildAndroidUrl("https://gateway.kugou.com/v3/get_my_info", params, bodyData)
        val headers = androidHeaders(dfid, mid, clientTime.toString(), "usercenter.kugou.com") +
            mapOf(
                "Cookie" to cookie,
                "User-Agent" to ANDROID_UA,
            )
        val resp = Net.post(url, bodyData, headers, "application/json") ?: return null
        if (resp.code !in 200..299) return null
        val text = resp.body.trim()
        if (!text.startsWith("{")) return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: root
        val nickname = firstNonEmptyCookie(
            data.optString("nickname"),
            data.optString("username"),
            data.optString("user_name"),
            data.optString("nick_name"),
            root.optString("nickname"),
            root.optString("username"),
        )
        if (nickname.isEmpty()) return null
        val avatar = firstNonEmptyCookie(
            data.optString("pic"),
            data.optString("user_pic"),
            data.optString("userpic"),
            data.optString("avatar"),
            root.optString("pic"),
            root.optString("avatar"),
        ).replaceFirst("http://", "https://")
        return PlatformProfile(userId = userId, nickname = nickname, avatarUrl = avatar)
    }

    /**
     * 登录成功后向风控登记这台设备，换回 `dfid`。失败静默（登录本身已经成立）。
     * 请求体是 AES-CBC 加密的设备指纹 JSON，`p` 为 RSA/PKCS#1 v1.5 加密的 `{aes, uid, token}`。
     */
    private fun registerLoginDevice(cookies: MutableMap<String, String>) {
        val seed = randomChars(6).lowercase(Locale.ROOT)
        val digest = md5Hex(seed)
        val aesKey = digest.substring(0, 16).toByteArray(Charsets.UTF_8)
        val aesIv = digest.substring(16, 32).toByteArray(Charsets.UTF_8)
        val deviceJson = JSONObject().apply {
            put("availableRamSize", 4983533568L)
            put("availableRomSize", 48114719)
            put("availableSDSize", 48114717)
            put("basebandVer", "")
            put("batteryLevel", 100)
            put("batteryStatus", 3)
            put("brand", "Redmi")
            put("buildSerial", "unknown")
            put("device", "marble")
            put("imei", cookies["KUGOU_API_GUID"].orEmpty())
            put("imsi", "")
            put("manufacturer", "Xiaomi")
            put("uuid", cookies["KUGOU_API_GUID"].orEmpty())
            for (sensor in SENSOR_KEYS) {
                put(sensor, false)
                put("${sensor}Value", "")
            }
        }.toString()
        val encrypted = aesCbcEncrypt(deviceJson.toByteArray(Charsets.UTF_8), aesKey, aesIv) ?: return
        val p = rsaPkcs1Hex(
            JSONObject().apply {
                put("aes", seed)
                put("uid", cookies["userid"].orEmpty())
                put("token", cookies["token"].orEmpty())
            }.toString()
        ) ?: return
        val data = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        val clientTime = nowSeconds()
        val dfid = firstNonEmptyCookie(cookies["dfid"], "-")
        val mid = firstNonEmptyCookie(cookies["KUGOU_API_MID"], "-")
        val params = linkedMapOf(
            "dfid" to dfid,
            "mid" to mid,
            "uuid" to "-",
            "appid" to LITE_APP_ID,
            "clientver" to LITE_VER,
            "clienttime" to clientTime,
            "token" to cookies["token"].orEmpty(),
            "userid" to cookies["userid"].orEmpty(),
            "part" to "1",
            "platid" to "1",
            "p" to p,
        )
        val url = buildAndroidUrl("https://userservice.kugou.com/risk/v2/r_register_dev", params, data)
        val headers = androidHeaders(dfid, mid, clientTime) +
            mapOf(
                "Cookie" to joinCookieMap(cookies),
                "User-Agent" to ANDROID_UA,
            )
        val resp = Net.post(url, data, headers, "application/json") ?: return
        if (resp.code !in 200..299) return
        val raw = resp.body.trim()
        val plain = if (raw.startsWith("{")) raw else {
            val bytes = runCatching { aesCbcDecrypt(raw.toByteArray(Charsets.ISO_8859_1), aesKey, aesIv) }
                .getOrNull() ?: return
            String(bytes, Charsets.UTF_8).trim()
        }
        if (!plain.startsWith("{")) return
        val root = runCatching { JSONObject(plain) }.getOrNull() ?: return
        if (root.optInt("status", 0) != 1) return
        val newDfid = root.optJSONObject("data")?.optString("dfid")?.trim().orEmpty()
        if (newDfid.isNotEmpty()) cookies["dfid"] = newDfid
    }

    // ------------------------------------------------------------------ 签名 / 编码

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun signParams(params: Map<String, String>): String =
        md5Hex(SIGN_KEY + params.entries.map { "${it.key}=${it.value}" }.sorted().joinToString("") + SIGN_KEY)

    private fun signAndroidParams(params: Map<String, String>, data: String): String =
        md5Hex(LITE_SIGN + params.entries.map { "${it.key}=${it.value}" }.sorted().joinToString("") + data + LITE_SIGN)

    private fun buildAndroidUrl(base: String, params: Map<String, String>, data: String): String {
        val signed = LinkedHashMap(params)
        signed["signature"] = signAndroidParams(params, data)
        return "$base?${queryString(signed)}"
    }

    private fun queryString(params: Map<String, String>): String =
        params.entries.sortedBy { it.key }.joinToString("&") { (k, v) -> "${Net.encode(k)}=${Net.encode(v)}" }

    private fun androidHeaders(dfid: String, mid: String, clientTime: String, router: String? = null): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["dfid"] = dfid
        headers["clienttime"] = clientTime
        headers["mid"] = mid
        headers["kg-rc"] = "1"
        headers["kg-thash"] = "5d816a0"
        headers["kg-rec"] = "1"
        headers["kg-rf"] = "B9EDA08A64250DEFFBCADDEE00F8F25F"
        if (router != null) headers["x-router"] = router
        return headers
    }

    private fun nowSeconds(): String = (System.currentTimeMillis() / 1000).toString()

    private fun createDevice(): MutableMap<String, String> {
        val guid = randomGuid()
        val mid = BigInteger(1, MessageDigest.getInstance("MD5").digest(guid.toByteArray(Charsets.UTF_8))).toString()
        return linkedMapOf(
            "KUGOU_API_GUID" to guid,
            "KUGOU_API_MID" to mid,
            "KUGOU_API_MAC" to randomChars(12),
            "KUGOU_API_DEV" to randomChars(16),
        )
    }

    private fun randomGuid(): String {
        val bytes = ByteArray(16)
        RANDOM.nextBytes(bytes)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    private fun randomChars(length: Int): String {
        val bytes = ByteArray(length)
        RANDOM.nextBytes(bytes)
        return buildString(length) {
            for (byte in bytes) append(CHARS[(byte.toInt() and 0xff) % CHARS.length])
        }
    }

    private fun aesCbcEncrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? = runCatching {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        cipher.doFinal(pkcs7Pad(data, 16))
    }.getOrNull()

    private fun aesCbcDecrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? = runCatching {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        pkcs7Unpad(cipher.doFinal(data))
    }.getOrNull()

    private fun pkcs7Pad(data: ByteArray, blockSize: Int): ByteArray {
        val pad = blockSize - (data.size % blockSize)
        val out = ByteArray(data.size + pad)
        System.arraycopy(data, 0, out, 0, data.size)
        for (i in 0 until pad) out[data.size + i] = pad.toByte()
        return out
    }

    private fun pkcs7Unpad(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        val pad = data.last().toInt() and 0xff
        if (pad !in 1..16 || pad > data.size) return data
        return data.copyOfRange(0, data.size - pad)
    }

    /** 账号资料接口的 `p`：零填充后直接做 RSA 幂运算，再输出 256 位大写十六进制。 */
    private fun rsaRawHex(payload: String): String {
        val publicKey = rsaPublicKey() ?: return ""
        val value = BigInteger(1, payload.toByteArray(Charsets.UTF_8))
        return value.modPow(publicKey.publicExponent, publicKey.modulus)
            .toString(16)
            .padStart(256, '0')
            .uppercase(Locale.ROOT)
    }

    /** 设备登记接口的 `p`：标准 RSA/PKCS#1 v1.5 填充，输出大写十六进制。 */
    private fun rsaPkcs1Hex(payload: String): String? {
        val publicKey = rsaPublicKey() ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, publicKey)
            cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02X".format(it) }
        }.getOrNull()
    }

    private fun rsaPublicKey(): RSAPublicKey? = runCatching {
        val der = Base64.decode(PUBLIC_KEY, Base64.DEFAULT)
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)) as RSAPublicKey
    }.getOrNull()

    companion object {
        private const val LITE_APP_ID = "3116"
        private const val QR_APP_ID = "1001"
        private const val LITE_VER = "11440"
        private const val SIGN_KEY = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
        private const val LITE_SIGN = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"
        private const val ANDROID_UA = "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"
        private const val PUBLIC_KEY =
            "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDECi0Np2UR87scwrvTr72L6oO01rBbbBPriSDFPxr3Z5syug0O24QyQO8bg27+0+4kBzTBTBOZ/WWU0WryL1JSXRTXLgFVxtzIY41Pe7lPOgsfTCn5kZcvKhYKJesKnnJDNr5/abvTGf+rHG3YRwsCHcQ08/q6ifSioBszvb3QiwIDAQAB"
        private const val CHARS = "1234567890ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private val SENSOR_KEYS = listOf(
            "accelerometer", "gravity", "gyroscope", "light", "magnetic",
            "orientation", "pressure", "step_counter", "temperature",
        )
        private val RANDOM = SecureRandom()

        private fun isValidUserId(value: String): Boolean =
            value.isNotEmpty() && value != "0" && value.all { it.isDigit() }
    }
}

/** 酷狗扫码取码响应的纯解析：`data.qrcode`，缺失返回 null。 */
internal fun parseKugouQrKey(body: String): String? {
    val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
    val key = root.optJSONObject("data")?.optString("qrcode")?.trim().orEmpty()
    return key.takeIf { it.isNotEmpty() }
}

/** 酷狗扫码状态响应的纯解析。 */
internal data class KugouQrState(val status: Int, val token: String = "", val userId: String = "")

internal fun parseKugouQrState(body: String): KugouQrState? {
    val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
    val data = root.optJSONObject("data") ?: return null
    val status = data.optInt("status", -99)
    val token = data.optString("token").trim()
    val rawUserId = data.opt("userid")
    val userId = when (rawUserId) {
        is Number -> rawUserId.toLong().toString()
        is String -> rawUserId.trim()
        else -> ""
    }
    return KugouQrState(status = status, token = token, userId = userId)
}

/** 酷狗扫码状态码映射：0/1 等待、2/3 已扫、4 成功、-1/5/6 过期，其余失败。 */
internal fun mapKugouQrStatus(status: Int): String = when (status) {
    4 -> "success"
    2, 3 -> "scanned"
    -1, 5, 6 -> "expired"
    0, 1 -> "waiting"
    else -> "failed"
}

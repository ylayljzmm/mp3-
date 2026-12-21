package com.suisheng.player.data.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 某平台已登录账号的展示信息（**不含凭据**，凭据加密存另一份文件）。 */
data class LinkedAccount(
    val platform: String,
    val nickname: String,
    val userId: String,
    val avatarUrl: String,
    val loggedInAt: Long,
    val expired: Boolean,
)

/**
 * 平台账号与登录凭据的本地存储（6.1）。
 *
 * ## 两个文件，各管各的
 *
 * - `filesDir/auth_accounts.json`：账号展示信息（昵称 / 头像地址 / 时间 / 是否已失效），
 *   明文 JSON —— 里面**没有任何 Cookie**；
 * - `filesDir/auth_credentials.bin`：全部平台的 Cookie（JSON `{平台: cookie}`）经
 *   Android Keystore 的 AES-256-GCM 加密后的密文（前 12 字节为随机 IV）。
 *   密钥不可导出、只在本机；文件被拷走也解不开。
 *
 * 这两个文件都在 `backup_rules.xml` / `data_extraction_rules.xml` 里排除，不进系统备份、
 * 不进换机迁移；也不进 `online_library.json`、不打日志（这里的 Log 只打「出现了异常」，
 * 不打印内容）。
 *
 * ## 失效语义
 *
 * 某平台被 [markExpired] 后：[cookie] 立即返回 null（不再拿坏凭据去请求），但账号行还在
 * （界面显示「已失效 · 重新登录」），直到用户重新登录或退出。
 */
class PlatformAccounts private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val accountsFile = File(appContext.filesDir, ACCOUNTS_FILE)
    private val credentialsFile = File(appContext.filesDir, CREDENTIALS_FILE)

    private val accounts = LinkedHashMap<String, LinkedAccount>()
    private var credentialCache: MutableMap<String, String>? = null

    init {
        loadAccounts()
    }

    // ------------------------------------------------------------------ 读取

    @Synchronized
    fun account(platform: String): LinkedAccount? = accounts[platform]

    @Synchronized
    fun accounts(): List<LinkedAccount> = accounts.values.toList()

    @Synchronized
    fun hasAny(): Boolean = accounts.isNotEmpty()

    /** 已登录（未失效）才返回 Cookie；已失效或未登录一律 null。 */
    @Synchronized
    fun cookie(platform: String): String? {
        val acc = accounts[platform] ?: return null
        if (acc.expired) return null
        waitForCredentials()
        return credentialCache?.get(platform)?.takeIf { it.isNotBlank() }
    }

    // ------------------------------------------------------------------ 写入

    @Synchronized
    fun saveLogin(platform: String, cookie: String, profile: com.suisheng.player.data.music.PlatformProfile): Boolean {
        waitForCredentials()
        val creds = credentialCache ?: LinkedHashMap()
        creds[platform] = cookie
        if (!persistCredentials(creds)) return false
        credentialCache = creds
        accounts[platform] = LinkedAccount(
            platform = platform,
            nickname = profile.nickname,
            userId = profile.userId,
            avatarUrl = profile.avatarUrl,
            loggedInAt = System.currentTimeMillis(),
            expired = false,
        )
        persistAccounts()
        return true
    }

    @Synchronized
    fun markExpired(platform: String) {
        val acc = accounts[platform] ?: return
        if (acc.expired) return
        accounts[platform] = acc.copy(expired = true)
        persistAccounts()
    }

    @Synchronized
    fun logout(platform: String) {
        accounts.remove(platform)
        persistAccounts()
        waitForCredentials()
        val creds = credentialCache
        if (creds != null && creds.remove(platform) != null) {
            if (!persistCredentials(creds)) {
                // 写失败就把内存也清掉，避免「界面已退出、内存还留着 Cookie」
                creds.remove(platform)
                runCatching { credentialsFile.delete() }
            }
        }
    }

    @Synchronized
    fun clearAll() {
        accounts.clear()
        persistAccounts()
        credentialCache = LinkedHashMap()
        runCatching { credentialsFile.delete() }
    }

    // ------------------------------------------------------------------ 落盘

    private fun loadAccounts() {
        runCatching {
            if (!accountsFile.isFile) return
            val text = accountsFile.readText(Charsets.UTF_8)
            val root = JSONObject(text).optJSONObject("accounts") ?: return
            val keys = root.keys()
            while (keys.hasNext()) {
                val platform = keys.next()
                val o = root.optJSONObject(platform) ?: continue
                val name = o.optString("nickname").trim()
                val userId = o.optString("userId").trim()
                if (name.isEmpty() || userId.isEmpty()) continue
                accounts[platform] = LinkedAccount(
                    platform = platform,
                    nickname = name,
                    userId = userId,
                    avatarUrl = o.optString("avatarUrl").trim(),
                    loggedInAt = o.optLong("loggedInAt", 0L),
                    expired = o.optBoolean("expired", false),
                )
            }
        }.onFailure { Log.w(TAG, "load accounts failed", it) }
    }

    private fun persistAccounts() {
        runCatching {
            val root = JSONObject()
            val arr = JSONObject()
            for (acc in accounts.values) {
                val o = JSONObject()
                o.put("nickname", acc.nickname)
                o.put("userId", acc.userId)
                o.put("avatarUrl", acc.avatarUrl)
                o.put("loggedInAt", acc.loggedInAt)
                o.put("expired", acc.expired)
                arr.put(acc.platform, o)
            }
            root.put("accounts", arr)
            writeAtomically(accountsFile, root.toString().toByteArray(Charsets.UTF_8))
        }.onFailure { Log.w(TAG, "persist accounts failed", it) }
    }

    private fun waitForCredentials() {
        if (credentialCache != null) return
        val loaded = LinkedHashMap<String, String>()
        runCatching {
            if (!credentialsFile.isFile) return
            val plain = KeystoreCipher.decrypt(credentialsFile.readBytes()) ?: return
            val json = JSONObject(plain)
            val keys = json.keys()
            while (keys.hasNext()) {
                val platform = keys.next()
                val cookie = json.optString(platform)
                if (cookie.isNotBlank()) loaded[platform] = cookie
            }
        }.onFailure { Log.w(TAG, "load credentials failed", it) }
        credentialCache = loaded
    }

    private fun persistCredentials(creds: Map<String, String>): Boolean = runCatching {
        val json = JSONObject()
        for ((platform, cookie) in creds) json.put(platform, cookie)
        val encrypted = KeystoreCipher.encrypt(json.toString())
            ?: return false
        writeAtomically(credentialsFile, encrypted)
        true
    }.getOrDefault(false)

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    companion object {
        private const val TAG = "PlatformAccounts"
        const val ACCOUNTS_FILE = "auth_accounts.json"
        const val CREDENTIALS_FILE = "auth_credentials.bin"

        @Volatile
        private var instance: PlatformAccounts? = null

        fun get(context: Context): PlatformAccounts =
            instance ?: synchronized(this) {
                instance ?: PlatformAccounts(context).also { instance = it }
            }
    }
}

/**
 * Android Keystore AES-GCM 封装：只做「字符串 ↔ 密文字节」。
 *
 * 密文格式：`12 字节 IV || ciphertext || 16 字节 tag`；密钥别名固定、首次使用时生成。
 * 任何失败（模拟器 / 被清过 Keystore / 密钥失效）都返回 null，由上层按「未登录」处理，
 * 绝不崩。
 */
internal object KeystoreCipher {
    private const val KEY_ALIAS = "suisheng_platform_credentials_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): ByteArray? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        iv + encrypted
    }.getOrNull()

    fun decrypt(data: ByteArray): String? = runCatching {
        if (data.size <= IV_BYTES) return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateKey(),
            GCMParameterSpec(TAG_BITS, data.copyOfRange(0, IV_BYTES)),
        )
        String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES), Charsets.UTF_8)
    }.getOrNull()
}

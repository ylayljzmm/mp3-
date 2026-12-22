package com.suisheng.player.ui

import android.app.Dialog
import android.content.Context
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.WindowManager
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import com.suisheng.player.R
import com.suisheng.player.data.SettingsRepository
import com.suisheng.player.data.auth.LanCookieServer
import com.suisheng.player.data.auth.LoginOutcome
import com.suisheng.player.data.auth.PlatformAccounts
import com.suisheng.player.data.auth.PlatformAuthClient
import com.suisheng.player.data.auth.PlatformAuthClients
import com.suisheng.player.data.auth.QrPoll
import com.suisheng.player.data.auth.QrScanHint
import com.suisheng.player.data.auth.QrSession
import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.data.music.Net
import com.suisheng.player.data.music.PlatformProfile
import com.suisheng.player.databinding.PanelQrLoginBinding
import com.suisheng.player.util.QrEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 平台登录面板（6.1 扫码登录 → 6.3 多平台统一登录）。
 *
 * 三条路（同一张面板内按平台能力切换）：
 * 1. **扫码**（网易云 / 酷狗 / QQ 音乐）：264dp 白底二维码 + 状态行；每 2 秒轮询一次，
 *    只在面板显示期间轮询，离开面板 / 关闭对话框立刻停；连续 3 次失败停下给「重试」；
 *    过期后清掉二维码给「刷新」。网易云、酷狗的二维码由本机根据登录链接生成；
 *    QQ 音乐走微信扫码，平台给的是二维码图片，下载后直接显示。
 * 2. **手机填写**（不想在车机上打字，所有平台可用）：车机显示局域网地址 + 6 位一次性配对码
 *    （5 分钟有效）；服务只在当前页存活。
 * 3. **粘贴 Cookie**（所有平台可用；酷我 / 咪咕没有公开扫码通道，**直接进这一页**）：
 *    长按粘贴 → 按平台校验 → 保存。
 *
 * 面板自己不存凭据：校验通过后交给 [PlatformAccounts]（加密落盘）；
 * 面板关闭时通过 [onFinished] 通知宿主刷新账号列表。
 */
object LoginPanel {

    private const val POLL_INTERVAL_MS = 2_000L
    private const val MAX_POLL_FAILURES = 3

    fun show(
        context: Context,
        platform: String,
        accounts: PlatformAccounts,
        settings: SettingsRepository,
        onFinished: () -> Unit = {},
    ) {
        val client = PlatformAuthClients.clientFor(platform) ?: return
        val platformLabel = context.getString(MusicSources.labelRes(platform))
        val binding = PanelQrLoginBinding.inflate(LayoutInflater.from(context))
        val dialog = PanelHost.build(context, binding.root, scrollable = true)
        val controller = Controller(
            context = context,
            binding = binding,
            dialog = dialog,
            platform = platform,
            platformLabel = platformLabel,
            client = client,
            accounts = accounts,
            settings = settings,
            onFinished = onFinished,
        )
        // 扫码页显示期间保持亮屏（设计硬要求：车机息屏后二维码扫不出来）
        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        dialog.setOnDismissListener { controller.dispose() }
        dialog.show()
        controller.start()
    }

    private enum class Stage { QR, LAN, COOKIE }

    private class Controller(
        private val context: Context,
        private val binding: PanelQrLoginBinding,
        private val dialog: Dialog,
        private val platform: String,
        private val platformLabel: String,
        private val auth: PlatformAuthClient,
        private val accounts: PlatformAccounts,
        private val settings: SettingsRepository,
        private val onFinished: () -> Unit,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var stage = Stage.QR
        private var pollJob: Job? = null
        private var lanServer: LanCookieServer? = null
        private var disposed = false
        private var completionStarted = false

        init {
            binding.qrTitle.text = context.getString(R.string.qr_login_title, platformLabel)
            binding.cookieHint.text = context.getString(cookieHintRes(platform))
            binding.btnQrRetry.setOnClickListener { startQr() }
            binding.btnUseLan.setOnClickListener { switchToLan() }
            binding.btnUseCookie.setOnClickListener { switchToCookie() }
            binding.btnLanBack.setOnClickListener { if (auth.supportsQr) startQr() else switchToCookie() }
            binding.btnCookieBack.setOnClickListener { if (auth.supportsQr) startQr() else switchToLan() }
            binding.btnCookieSave.setOnClickListener { submitCookie() }
            if (!auth.supportsQr) {
                // 没有扫码通道的平台：两个次级页互为退路，不出现「返回扫码」
                binding.btnLanBack.text = context.getString(R.string.qr_back_to_cookie)
                binding.btnCookieBack.text = context.getString(R.string.qr_switch_lan)
            }
        }

        fun start() {
            if (auth.supportsQr) startQr() else switchToCookie()
        }

        fun dispose() {
            if (disposed) return
            disposed = true
            stopPoll()
            stopLan()
            scope.cancel()
            onFinished()
        }

        // ------------------------------------------------------------------ 扫码

        private fun startQr() {
            if (disposed || !auth.supportsQr) return
            stopLan()
            stopPoll()
            showStage(Stage.QR)
            clearQr()
            setStatus(context.getString(R.string.qr_status_generating))
            pollJob = scope.launch {
                val session = withContext(Dispatchers.IO) { auth.createQr() }
                if (session == null) {
                    showRetryState(context.getString(R.string.qr_status_offline))
                    return@launch
                }
                if (!showQr(session)) {
                    showRetryState(context.getString(R.string.qr_status_failed))
                    return@launch
                }
                setStatus(waitingText())
                var failures = 0
                while (isActive && stage == Stage.QR && dialog.isShowing) {
                    delay(POLL_INTERVAL_MS)
                    if (stage != Stage.QR || !dialog.isShowing) break
                    val result = withContext(Dispatchers.IO) { auth.pollQr(session.key) }
                    when (result) {
                        QrPoll.Waiting -> {
                            failures = 0
                            setStatus(waitingText())
                        }
                        QrPoll.Scanned -> {
                            failures = 0
                            setStatus(scannedText())
                        }
                        QrPoll.Expired -> {
                            showRetryState(context.getString(R.string.qr_status_expired))
                            return@launch
                        }
                        is QrPoll.Confirmed -> {
                            setStatus(context.getString(R.string.qr_status_confirming))
                            val outcome = withContext(Dispatchers.IO) { auth.confirmQrCookie(result.cookie) }
                            if (outcome is LoginOutcome.Ok) {
                                completeLogin(outcome)
                            } else {
                                showRetryState(context.getString(R.string.qr_status_failed))
                            }
                            return@launch
                        }
                        QrPoll.Failed -> {
                            failures++
                            if (failures >= MAX_POLL_FAILURES) {
                                showRetryState(context.getString(R.string.qr_status_offline))
                                return@launch
                            }
                        }
                    }
                }
            }
        }

        /** 把二维码显示出来：文本内容本机编码，图片先下载解码；失败返回 false。 */
        private suspend fun showQr(session: QrSession): Boolean {
            val content = session.content
            if (!content.isNullOrBlank()) {
                val matrix = runCatching { QrEncoder.encode(content) }.getOrNull() ?: return false
                binding.qrImage.isVisible = false
                binding.qrCode.isVisible = true
                binding.qrCode.setMatrix(matrix)
                return true
            }
            val imageUrl = session.imageUrl
            if (!imageUrl.isNullOrBlank()) {
                val bitmap = withContext(Dispatchers.IO) {
                    val bytes = Net.getBytes(imageUrl, mapOf("Referer" to "https://open.weixin.qq.com/"))
                        ?: return@withContext null
                    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                } ?: return false
                binding.qrCode.setMatrix(null)
                binding.qrCode.isVisible = false
                binding.qrImage.setImageBitmap(bitmap)
                binding.qrImage.isVisible = true
                return true
            }
            return false
        }

        private fun clearQr() {
            binding.qrCode.setMatrix(null)
            binding.qrCode.isVisible = true
            binding.qrImage.setImageDrawable(null)
            binding.qrImage.isVisible = false
        }

        private fun waitingText(): String =
            if (auth.scanHint == QrScanHint.WECHAT) {
                context.getString(R.string.qr_status_waiting_wechat)
            } else {
                context.getString(R.string.qr_status_waiting, platformLabel)
            }

        private fun scannedText(): String =
            if (auth.scanHint == QrScanHint.WECHAT) {
                context.getString(R.string.qr_status_scanned_wechat)
            } else {
                context.getString(R.string.qr_status_scanned)
            }

        private fun showRetryState(message: String) {
            clearQr()
            setStatus(message, error = true)
            binding.qrStatus.isClickable = true
            binding.qrStatus.setOnClickListener { startQr() }
            binding.btnQrRetry.isVisible = true
        }

        // ------------------------------------------------------------------ 手机填写

        private fun switchToLan() {
            if (disposed) return
            stopPoll()
            showStage(Stage.LAN)
            setStatus(context.getString(R.string.qr_receive_hint))
            startLanSession()
        }

        private fun startLanSession() {
            stopLan()
            binding.lanStatus.text = context.getString(R.string.lan_waiting)
            val server = LanCookieServer { raw ->
                binding.root.post {
                    if (!disposed && stage == Stage.LAN) {
                        scope.launch { handleLanCookie(raw) }
                    }
                }
            }
            val session = server.start()
            if (session == null) {
                binding.lanUrl.isVisible = false
                binding.lanCodeLabel.isVisible = false
                binding.lanCode.isVisible = false
                binding.lanHint.isVisible = false
                binding.lanStatus.text = context.getString(R.string.lan_no_wifi)
                return
            }
            lanServer = server
            binding.lanUrl.isVisible = true
            binding.lanCodeLabel.isVisible = true
            binding.lanCode.isVisible = true
            binding.lanHint.isVisible = true
            binding.lanUrl.text = session.url
            binding.lanCode.text = session.pairingCode
        }

        private suspend fun handleLanCookie(raw: String) {
            binding.lanStatus.text = context.getString(R.string.lan_received)
            val outcome = withContext(Dispatchers.IO) { auth.loginWithCookie(raw) }
            when (outcome) {
                is LoginOutcome.Ok -> {
                    stopLan()
                    completeLogin(outcome)
                }
                LoginOutcome.Invalid -> {
                    // 配对码已用掉：重新开一轮（新码），让用户回手机上再提交一次
                    startLanSession()
                    binding.lanStatus.text = context.getString(R.string.lan_invalid)
                }
            }
        }

        // ------------------------------------------------------------------ 粘贴 Cookie

        private fun switchToCookie() {
            if (disposed) return
            stopPoll()
            stopLan()
            showStage(Stage.COOKIE)
            setStatus(context.getString(R.string.cookie_status_tip))
            binding.cookieError.isVisible = false
            binding.btnCookieSave.isEnabled = true
        }

        private fun submitCookie() {
            val raw = binding.cookieInput.text?.toString().orEmpty()
            if (raw.isBlank()) {
                binding.cookieError.text = context.getString(R.string.cookie_invalid)
                binding.cookieError.isVisible = true
                return
            }
            binding.btnCookieSave.isEnabled = false
            binding.cookieError.isVisible = false
            scope.launch {
                val outcome = withContext(Dispatchers.IO) { auth.loginWithCookie(raw) }
                binding.btnCookieSave.isEnabled = true
                when (outcome) {
                    is LoginOutcome.Ok -> completeLogin(outcome)
                    LoginOutcome.Invalid -> {
                        binding.cookieError.text = context.getString(R.string.cookie_invalid)
                        binding.cookieError.isVisible = true
                    }
                }
            }
        }

        // ------------------------------------------------------------------ 收尾

        private suspend fun completeLogin(outcome: LoginOutcome.Ok) {
            if (completionStarted) return
            completionStarted = true
            stopLan()
            // 加密落盘放 IO：Keystore 首次生成密钥在部分车机上会卡几十毫秒
            val saved = withContext(Dispatchers.IO) {
                accounts.saveLogin(platform, outcome.cookie, outcome.profile)
            }
            if (!saved) {
                completionStarted = false
                setStatus(context.getString(R.string.login_save_failed), error = true)
                if (stage == Stage.QR) {
                    binding.btnQrRetry.isVisible = true
                } else if (stage == Stage.COOKIE) {
                    binding.btnCookieSave.isEnabled = true
                    binding.cookieError.text = context.getString(R.string.login_save_failed)
                    binding.cookieError.isVisible = true
                }
                return
            }
            settings.clearAccountExpiryNotice(platform)
            showSuccessAndDismiss(outcome.profile)
        }

        private fun showSuccessAndDismiss(profile: PlatformProfile) {
            setStatus(
                context.getString(R.string.qr_status_success, profile.nickname),
                colorAttr = com.google.android.material.R.attr.colorPrimary,
            )
            scope.launch {
                delay(900)
                dialog.dismiss()
            }
        }

        private fun showStage(target: Stage) {
            stage = target
            binding.qrPage.isVisible = target == Stage.QR
            binding.lanPage.isVisible = target == Stage.LAN
            binding.cookiePage.isVisible = target == Stage.COOKIE
            binding.btnQrRetry.isVisible = false
            binding.qrStatus.isClickable = false
            binding.qrStatus.setOnClickListener(null)
        }

        private fun setStatus(
            text: String,
            error: Boolean = false,
            colorAttr: Int = if (error) com.google.android.material.R.attr.colorError
            else com.google.android.material.R.attr.colorOnSurface,
        ) {
            binding.qrStatus.text = text
            binding.qrStatus.setTextColor(MaterialColors.getColor(binding.qrStatus, colorAttr))
        }

        private fun stopPoll() {
            pollJob?.cancel()
            pollJob = null
        }

        private fun stopLan() {
            lanServer?.stop()
            lanServer = null
        }
    }

    /** 各平台 Cookie 的获取提示（粘贴 / 手机填写共用）。 */
    private fun cookieHintRes(platform: String): Int = when (platform) {
        MusicSources.KUGOU -> R.string.cookie_hint_kugou
        MusicSources.TENCENT -> R.string.cookie_hint_qq
        MusicSources.KUWO -> R.string.cookie_hint_kuwo
        MusicSources.MIGU -> R.string.cookie_hint_migu
        else -> R.string.cookie_hint
    }
}

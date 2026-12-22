package com.suisheng.player.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.suisheng.player.R
import com.suisheng.player.data.SettingsRepository
import com.suisheng.player.data.auth.LinkedAccount
import com.suisheng.player.data.auth.PlatformAccounts
import com.suisheng.player.data.music.MusicSourceSpec
import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.databinding.PanelPlatformAccountsBinding
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * 平台账号面板（6.1，入口：设置 › 平台账号）。
 *
 * 每个平台一行，按 [MusicSources] 的顺序列出并如实标注状态：
 * - 已登录：昵称 + 「可播放会员曲目、可看我的歌单」+ 「退出登录」（二次确认）；
 * - 已失效：「登录已失效，点一下重新登录」+ 「重新登录」；
 * - 未登录：按平台能力给入口（6.3 起五个平台都可登录）——有扫码通道的给「扫码登录」，
 *   只有 Cookie 通道的（酷我 / 咪咕）给「Cookie 登录」；点进去都在同一个 [LoginPanel] 里
 *   完成，面板内再按平台支持情况提供扫码 / 手机填写 / 粘贴 Cookie。
 *
 * 退出登录与清除全部都会删掉本机保存的凭据（`PlatformAccounts`），其它平台不受影响。
 */
object PlatformAccountsPanel {

    fun show(context: Context, onDismiss: () -> Unit = {}) {
        val binding = PanelPlatformAccountsBinding.inflate(LayoutInflater.from(context))
        val dialog = PanelHost.build(context, binding.root, scrollable = true)
        val accounts = PlatformAccounts.get(context)
        val settings = SettingsRepository(context)
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        lateinit var refresh: () -> Unit
        refresh = {
            binding.accountsList.removeAllViews()
            for (spec in MusicSources.all()) {
                binding.accountsList.addView(
                    buildRow(
                        context = context,
                        spec = spec,
                        account = accounts.account(spec.id),
                        accounts = accounts,
                        settings = settings,
                        dp = ::dp,
                        onChanged = { refresh() },
                    )
                )
            }
            binding.btnClearAll.isVisible = accounts.hasAny()
        }

        binding.btnAccountsClose.setOnClickListener { dialog.dismiss() }
        binding.btnClearAll.setOnClickListener {
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.platform_accounts_clear_all)
                .setMessage(R.string.platform_accounts_clear_all_message)
                .setNegativeButton(R.string.platform_accounts_logout_cancel, null)
                .setPositiveButton(R.string.platform_accounts_clear_confirm) { _, _ ->
                    accounts.clearAll()
                    refresh()
                }
                .show()
        }
        dialog.setOnDismissListener { onDismiss() }
        refresh()
        dialog.show()
    }

    private fun buildRow(
        context: Context,
        spec: MusicSourceSpec,
        account: LinkedAccount?,
        accounts: PlatformAccounts,
        settings: SettingsRepository,
        dp: (Int) -> Int,
        onChanged: () -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            setPadding(dp(24), dp(10), dp(24), dp(10))
        }

        if (account != null && account.avatarUrl.startsWith("http")) {
            val avatar = ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = null
            }
            loadAvatar(avatar, account.avatarUrl)
            row.addView(avatar)
        }

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameView = TextView(context).apply {
            text = context.getString(spec.labelRes)
            textSize = 16f
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
        }
        val statusView = TextView(context).apply {
            textSize = 13f
            setPadding(0, dp(2), 0, 0)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        statusView.text = when {
            account != null && !account.expired -> {
                if (spec.id == com.suisheng.player.data.music.MusicSources.NETEASE) {
                    context.getString(R.string.platform_accounts_logged_in_cap, account.nickname)
                } else {
                    context.getString(R.string.platform_accounts_logged_in, account.nickname)
                }
            }
            account != null && account.expired -> context.getString(R.string.platform_accounts_expired)
            spec.supportsLogin -> context.getString(R.string.platform_accounts_not_logged_in)
            spec.direct -> context.getString(R.string.platform_accounts_no_login_needed)
            else -> context.getString(R.string.platform_accounts_login_unsupported)
        }
        textColumn.addView(nameView)
        textColumn.addView(statusView)
        row.addView(textColumn)

        if (spec.supportsLogin) {
            val hasQr = com.suisheng.player.data.auth.PlatformAuthClients.clientFor(spec.id)?.supportsQr == true
            val buttonTextRes = when {
                account == null -> if (hasQr) R.string.platform_accounts_action_login else R.string.platform_accounts_action_cookie_login
                account.expired -> R.string.platform_accounts_action_relogin
                else -> R.string.platform_accounts_action_logout
            }
            val action = MaterialButton(
                context,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = context.getString(buttonTextRes)
                isAllCaps = false
                minHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48),
                ).apply { marginStart = dp(8) }
            }
            action.setOnClickListener {
                when {
                    account == null || account.expired -> {
                        LoginPanel.show(
                            context = context,
                            platform = spec.id,
                            accounts = accounts,
                            settings = settings,
                            onFinished = { onChanged() },
                        )
                    }
                    else -> {
                        MaterialAlertDialogBuilder(context)
                            .setTitle(R.string.platform_accounts_logout_title)
                            .setMessage(R.string.platform_accounts_logout_message)
                            .setNegativeButton(R.string.platform_accounts_logout_cancel, null)
                            .setPositiveButton(R.string.platform_accounts_logout_confirm) { _, _ ->
                                accounts.logout(spec.id)
                                onChanged()
                            }
                            .show()
                    }
                }
            }
            row.addView(action)
        }
        return row
    }

    /** 头像下载：小图、失败静默；页面被刷掉后（tag 变了）丢弃结果。 */
    private fun loadAvatar(view: ImageView, url: String) {
        view.tag = url
        thread(start = true, isDaemon = true) {
            val bitmap = runCatching {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6_000
                    readTimeout = 8_000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                try {
                    connection.inputStream.use { BitmapFactory.decodeStream(it) }
                } finally {
                    connection.disconnect()
                }
            }.getOrNull() ?: return@thread
            view.post {
                if (view.tag == url) {
                    view.setImageBitmap(bitmap)
                } else {
                    bitmap.recycle()
                }
            }
        }
    }
}

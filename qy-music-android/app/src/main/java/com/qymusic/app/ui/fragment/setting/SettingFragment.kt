package com.qymusic.app.ui.fragment.setting

import android.content.Intent
import android.view.View
import android.graphics.Color
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drake.tooltip.toast
import com.qymusic.app.BuildConfig
import com.qymusic.app.R
import com.qymusic.app.account.AccountRepository
import com.qymusic.app.account.CredentialSync
import com.qymusic.app.base.BaseMusicAppbarFragment
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentSettingBinding
import com.qymusic.app.enums.MusicBridge
import com.qymusic.app.sync.SyncRepository
import com.qymusic.app.sync.SyncSnapshot
import com.qymusic.app.utils.AppUpdater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 设置页：按设计稿重组为「云端管理 / 界面设置 / 播放 / 播放音源 / 通用 / 关于与联系」
 */
class SettingFragment : BaseMusicAppbarFragment<FragmentSettingBinding>(R.layout.fragment_setting) {

    companion object {
        private const val WEBSITE = "https://www.qyder.com"
    }

    override fun initView() {
        // 磨砂玻璃背景 + 透明 AppBar，让渐变透上来
        baseContentBinding.root.setBackgroundResource(R.drawable.bg_settings_glass)
        baseContentBinding.appbar.setBackgroundColor(Color.TRANSPARENT)
        baseContentBinding.toolbar.setBackgroundColor(Color.TRANSPARENT)

        binding.itemWebsite.setOnClickListener { openWebsite() }
        binding.itemCheckUpdate.setOnClickListener {
            AppUpdater.check(requireActivity() as AppCompatActivity, manual = true)
        }
        binding.itemQuality.setOnClickListener {
            navigateToDestination(R.id.qualityFragment)
        }
        binding.itemManageSource.setOnClickListener {
            navigateToDestination(R.id.sourceFragment)
        }
        binding.itemStorageManager.setOnClickListener {
            navigateToDestination(R.id.storageManagerFragment)
        }
        binding.itemDeviceSync.setOnClickListener { showDeviceSyncDialog() }

        binding.itemGeneralSettings.setOnClickListener {
            navigateToDestination(R.id.generalSettingsFragment)
        }
        binding.itemInterfaceSettings.setOnClickListener {
            navigateToDestination(R.id.interfaceSettingsFragment)
        }
        binding.itemLicense.setOnClickListener {
            navigateToDestination(R.id.licenseFragment)
        }
        binding.itemTerms.setOnClickListener {
            // 隐私政策已并入用户协议，一起展示
            showLongTextDialog(
                "用户协议与隐私政策",
                getString(R.string.terms_content) + "<br><br>" + getString(R.string.privacy_content)
            )
        }
    }

    override fun initData() {
    }

    override fun onResume() {
        super.onResume()
        refreshSummary()
    }

    // ------------------------------------------------------------------ 摘要

    private fun refreshSummary() {
        binding.tvVersion.text = "版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

        binding.tvQualityValue.text =
            MusicBridge.getBridgeForLevel(SPConfig.currentBridge()).displayName

        val hasUpdate = AppUpdater.hasPendingUpdate
        binding.dotUpdate.visibility = if (hasUpdate) View.VISIBLE else View.GONE
        binding.tvUpdateState.text = if (hasUpdate && AppUpdater.pendingVersionName.isNotBlank()) {
            "发现新版本 ${AppUpdater.pendingVersionName} · 点击更新"
        } else {
            "当前 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · 点击检查"
        }

        val snapshot = SyncRepository.snapshot.value
        binding.tvDeviceSyncState.text = when {
            !SPConfig.isAccountLoggedIn() -> "未登录账号"
            snapshot == null -> "已登录 · 正在连接同步"
            snapshot.state.activeDeviceId == SyncRepository.deviceId -> "已登录 · 本机正在出声"
            else -> {
                val active = snapshot.devices.firstOrNull { it.active }?.name ?: "无"
                "已登录 · 正在由「$active」出声"
            }
        }
    }

    // ------------------------------------------------------------------ 关于

    private fun showLongTextDialog(title: String, content: String) {
        if (!isAdded) {
            return
        }
        // 协议正文是 HTML（标题加粗 + 段落换行），统一交给 HtmlCompat 渲染
        val text = androidx.core.text.HtmlCompat.fromHtml(
            content,
            androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton("关闭", null)
            .show()
    }

    // ------------------------------------------------------------------ 官网 / 邮件

    private fun openWebsite() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, WEBSITE.toUri()))
        } catch (e: Exception) {
            toast("没有找到可用的浏览器")
        }
    }

    // ------------------------------------------------------------------ 设备同步 + 账号

    private fun showDeviceSyncDialog() {
        if (!isAdded) {
            return
        }
        val context = requireContext()
        val pad = (20 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val accountView = TextView(context)
        val statusView = TextView(context)
        val trackView = TextView(context)
        val devicesBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        fun actionButton(text: String, onClick: () -> Unit): Button = Button(context).apply {
            this.text = text
            setOnClickListener { onClick() }
        }

        val accountRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        accountRow.addView(actionButton("登录 / 注册") { showAccountDialog() })
        accountRow.addView(actionButton("退出登录") { logoutAccount() })

        val controlRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        controlRow.addView(actionButton("播放") { sendSyncCommand("play") })
        controlRow.addView(actionButton("暂停") { sendSyncCommand("pause") })
        controlRow.addView(actionButton("上一首") { sendSyncCommand("prev") })
        controlRow.addView(actionButton("下一首") { sendSyncCommand("next") })

        root.addView(accountView)
        root.addView(accountRow)
        root.addView(statusView)
        root.addView(trackView)
        root.addView(controlRow)
        root.addView(devicesBox)

        MaterialAlertDialogBuilder(context)
            .setTitle("设备同步")
            .setView(root)
            .setPositiveButton("关闭", null)
            .show()

        // 对话框自己每秒拉一次状态，保证没在播放时也能看到设备列表
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    if (SPConfig.isAccountLoggedIn()) {
                        runCatching { SyncRepository.ensureAttached(requireContext()) }
                        runCatching { SyncRepository.poll() }
                    }
                    renderSyncState(accountView, statusView, trackView, devicesBox, controlRow)
                    delay(1000)
                }
            }
        }
    }

    private fun renderSyncState(
        accountView: TextView,
        statusView: TextView,
        trackView: TextView,
        devicesBox: LinearLayout,
        controlRow: LinearLayout,
    ) {
        val context = devicesBox.context
        val loggedIn = SPConfig.isAccountLoggedIn()
        accountView.text = if (loggedIn) {
            "账号：${SPConfig.accountEmail()}"
        } else {
            "未登录账号。登录后同一账号的手机 / 电脑可以互相控制、切换由谁出声。"
        }
        controlRow.visibility = if (loggedIn) View.VISIBLE else View.GONE

        val snapshot: SyncSnapshot? = SyncRepository.snapshot.value
        if (!loggedIn || snapshot == null) {
            statusView.text = if (loggedIn) "正在连接同步服务…" else ""
            trackView.text = ""
            devicesBox.removeAllViews()
            return
        }

        val state = snapshot.state
        val activeName = snapshot.devices.firstOrNull { it.active }?.name ?: "无"
        statusView.text = if (state.activeDeviceId == SyncRepository.deviceId) {
            "已连接 · 本机正在出声"
        } else {
            "已连接 · 正在由「$activeName」出声"
        }

        val track = state.track
        trackView.text = if (track == null) {
            "当前没有歌曲"
        } else {
            val pos = state.positionMs.coerceAtLeast(0L)
            String.format(
                "%s - %s · %02d:%02d",
                track.name.orEmpty(),
                track.artist.orEmpty(),
                pos / 60000,
                (pos / 1000) % 60,
            )
        }

        devicesBox.removeAllViews()
        snapshot.devices.forEach { device ->
            val self = device.id == SyncRepository.deviceId
            val label = buildString {
                append(device.name.ifBlank { "未命名设备" })
                append("（${device.platform}）")
                if (self) append(" 本机")
                if (device.active) append(" 正在出声")
            }
            devicesBox.addView(
                Button(context).apply {
                    text = label
                    isEnabled = !device.active
                    setOnClickListener {
                        viewLifecycleOwner.lifecycleScope.launch {
                            SyncRepository.selectOutput(device.id)
                        }
                    }
                }
            )
        }
    }

    private fun showAccountDialog() {
        if (!isAdded) {
            return
        }
        val context = requireContext()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val emailInput = EditText(context).apply { hint = "邮箱" }
        val passwordInput = EditText(context).apply {
            hint = "密码（6~64 位）"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(emailInput)
            addView(passwordInput)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("登录 / 注册")
            .setView(box)
            .setPositiveButton("登录") { _, _ ->
                doLogin(emailInput.text?.toString().orEmpty(), passwordInput.text?.toString().orEmpty())
            }
            .setNeutralButton("注册") { _, _ ->
                doRegister(emailInput.text?.toString().orEmpty(), passwordInput.text?.toString().orEmpty())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doLogin(email: String, password: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { AccountRepository.login(email, password) }
                .onSuccess {
                    toast("已登录 ${it.email}")
                    CredentialSync.downloadAll()
                    SyncRepository.ensureAttached(requireContext())
                }
                .onFailure { toast(it.message ?: "登录失败") }
        }
    }

    private fun doRegister(email: String, password: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { AccountRepository.register(email, password) }
                .onSuccess {
                    toast("已注册并登录 ${it.email}")
                    CredentialSync.downloadAll()
                    SyncRepository.ensureAttached(requireContext())
                }
                .onFailure { toast(it.message ?: "注册失败") }
        }
    }

    private fun logoutAccount() {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { SyncRepository.leave() }
            AccountRepository.logoutLocal()
            toast("已退出登录")
        }
    }

    private fun sendSyncCommand(type: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            SyncRepository.command(type)
        }
    }

}

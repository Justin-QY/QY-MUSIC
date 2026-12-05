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
            snapshot == null -> "未连接"
            else -> {
                val active = snapshot.devices.firstOrNull { it.active }?.name ?: "无"
                if (snapshot.state.activeDeviceId == SyncRepository.deviceId) {
                    "已连接 · 本机正在出声（配对码 ${snapshot.state.code}）"
                } else {
                    "已连接 · 正在由「$active」出声（配对码 ${snapshot.state.code}）"
                }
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

    // ------------------------------------------------------------------ 设备同步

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
        val statusView = TextView(context)
        val codeView = TextView(context)
        val trackView = TextView(context)
        val devicesBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        fun actionButton(text: String, onClick: () -> Unit): Button = Button(context).apply {
            this.text = text
            setOnClickListener { onClick() }
        }

        val sessionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        sessionRow.addView(actionButton("创建会话") { createSyncSession() })
        sessionRow.addView(actionButton("加入会话") { promptJoinSession() })
        sessionRow.addView(actionButton("断开") { leaveSyncSession() })

        val controlRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        controlRow.addView(actionButton("播放") { sendSyncCommand("play") })
        controlRow.addView(actionButton("暂停") { sendSyncCommand("pause") })
        controlRow.addView(actionButton("上一首") { sendSyncCommand("prev") })
        controlRow.addView(actionButton("下一首") { sendSyncCommand("next") })

        root.addView(statusView)
        root.addView(codeView)
        root.addView(sessionRow)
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
                    runCatching { SyncRepository.poll() }
                    renderSyncState(statusView, codeView, trackView, devicesBox)
                    delay(1000)
                }
            }
        }
    }

    private fun renderSyncState(
        statusView: TextView,
        codeView: TextView,
        trackView: TextView,
        devicesBox: LinearLayout,
    ) {
        val context = devicesBox.context
        val snapshot: SyncSnapshot? = SyncRepository.snapshot.value
        if (snapshot == null) {
            statusView.text = "未连接"
            codeView.text = ""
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
        codeView.text = "配对码：${state.code}（另一台设备用它加入）"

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

    private fun createSyncSession() {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { SyncRepository.create(requireContext()) }
                .onSuccess { toast("已创建，配对码 ${it.state.code}") }
                .onFailure { toast(it.message ?: "创建失败") }
        }
    }

    private fun promptJoinSession() {
        if (!isAdded) {
            return
        }
        val input = EditText(requireContext()).apply { hint = "6 位配对码" }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("加入同步会话")
            .setView(input)
            .setPositiveButton("加入") { _, _ ->
                val code = input.text?.toString().orEmpty()
                if (code.isBlank()) {
                    toast("请输入配对码")
                    return@setPositiveButton
                }
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { SyncRepository.join(requireContext(), code) }
                        .onSuccess { toast("已加入") }
                        .onFailure { toast(it.message ?: "加入失败") }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun leaveSyncSession() {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { SyncRepository.leave() }
            toast("已断开")
        }
    }

    private fun sendSyncCommand(type: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            SyncRepository.command(type)
        }
    }

}

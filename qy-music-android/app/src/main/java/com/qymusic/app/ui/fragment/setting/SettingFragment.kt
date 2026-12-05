package com.qymusic.app.ui.fragment.setting

import android.content.Intent
import android.view.View
import android.graphics.Color
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drake.tooltip.toast
import com.qymusic.app.BuildConfig
import com.qymusic.app.R
import com.qymusic.app.account.AccountRepository
import com.qymusic.app.base.BaseMusicAppbarFragment
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentSettingBinding
import com.qymusic.app.enums.MusicBridge
import com.qymusic.app.sync.SyncRepository
import com.qymusic.app.sync.SyncSnapshot
import com.qymusic.app.sync.SyncUi
import com.qymusic.app.ui.dialog.AccountSheet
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
        binding.itemDeviceSync.setOnClickListener { navigateToDestination(R.id.deviceSyncFragment) }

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

}

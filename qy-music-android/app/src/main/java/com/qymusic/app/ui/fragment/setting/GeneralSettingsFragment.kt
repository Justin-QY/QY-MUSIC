package com.qymusic.app.ui.fragment.setting

import android.graphics.Color
import androidx.appcompat.app.AppCompatDelegate
import com.drake.tooltip.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hjq.permissions.Permission
import com.hjq.permissions.XXPermissions
import com.qymusic.app.R
import com.qymusic.app.base.BaseMusicAppbarFragment
import com.qymusic.app.databinding.FragmentGeneralSettingsBinding
import com.qymusic.app.utils.KeepAliveUtils

/**
 * 通用设置（设置 → 通用设置）。
 *
 * - 主题：跟随系统 / 浅色 / 深色，写入 [SPConfig.THEME_MODE] 并统一用
 *   [AppCompatDelegate.setDefaultNightMode] 应用，设置页不再单独持有主题逻辑；
 * - 默认启动页：写入 [SPConfig.START_PAGE]，由 [NavModules.startPage] 过滤隐藏模块，
 *   MainActivity 冷启动后跳转。
 *
 * 所有配置都在 SPConfig，页面不持有状态，onResume 重新同步一次。
 */
class GeneralSettingsFragment :
  BaseMusicAppbarFragment<FragmentGeneralSettingsBinding>(R.layout.fragment_general_settings) {

  override fun initView() {
    // 与设置页一致的磨砂玻璃背景 + 透明 AppBar
    baseContentBinding.root.setBackgroundResource(R.drawable.bg_settings_glass)
    baseContentBinding.appbar.setBackgroundColor(Color.TRANSPARENT)
    baseContentBinding.toolbar.setBackgroundColor(Color.TRANSPARENT)

    binding.itemKeepAlive.setOnClickListener {
      showKeepAliveDialog()
    }

    binding.itemStorageManager.setOnClickListener {
      navigateToDestination(R.id.storageManagerFragment)
    }
  }

  /**
   * 后台保活：忽略电池优化（避免后台播放被系统清理）、通知权限（前台播放通知）、
   * 自启动管理（小米 / 澎湃 OS）。
   */
  private fun showKeepAliveDialog() {
    val context = requireContext()
    val batteryGranted = KeepAliveUtils.isIgnoringBatteryOptimizations(context)
    val notificationGranted = KeepAliveUtils.hasNotificationPermission(context)
    val items = arrayOf(
      if (batteryGranted) "电池优化：已关闭" else "关闭电池优化",
      if (notificationGranted) "通知权限：已开启" else "授予通知权限",
      "自启动管理",
    )
    com.qymusic.app.widget.GlassDropdown.show(binding.itemKeepAlive, listOf("一键前往系统设置") + items) { which ->
        when (which) {
          0 -> KeepAliveUtils.openBackgroundSettings(requireActivity())
          1 -> {
            if (batteryGranted) {
              toast("已关闭电池优化")
            } else {
              KeepAliveUtils.requestIgnoreBatteryOptimizations(requireActivity())
            }
          }

          2 -> {
            if (notificationGranted) {
              toast("通知权限已开启")
            } else {
              XXPermissions.with(requireActivity())
                .permission(Permission.POST_NOTIFICATIONS)
                .request(null)
            }
          }

          3 -> KeepAliveUtils.openAutoStartSettings(requireActivity())
        }
    }
  }

  override fun initData() {
  }

  override fun onResume() {
    super.onResume()
    syncUi()
  }

  private fun syncUi() {
    binding.tvKeepAliveState.text = KeepAliveUtils.statusSummary(requireContext())
  }

}

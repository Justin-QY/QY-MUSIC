package com.qymusic.app.utils

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * 后台保活：状态查询 + 系统设置入口。
 *
 * 系统清理后台进程会让播放服务一起消失（表现为回到 App 时重新加载、歌被暂停），
 * 这里统一提供「忽略电池优化 / 通知权限 / 自启动管理」的检测和跳转，
 * 启动弹窗与「通用设置 → 后台保活」共用。
 */
object KeepAliveUtils {

  /** 是否已允许忽略电池优化（6.0 以下没有该限制） */
  fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
      return true
    }
    val powerManager = context.getSystemService(PowerManager::class.java) ?: return true
    return powerManager.isIgnoringBatteryOptimizations(context.packageName)
  }

  /** 是否已授予通知权限（13 以下默认视为有权限） */
  fun hasNotificationPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
      PackageManager.PERMISSION_GRANTED

  /** 是否已经全部配置好：忽略电池优化 + 通知权限 */
  fun isFullyConfigured(context: Context): Boolean =
    isIgnoringBatteryOptimizations(context) && hasNotificationPermission(context)

  fun requestIgnoreBatteryOptimizations(activity: Activity) {
    val intent = Intent(
      Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
      Uri.parse("package:${activity.packageName}"),
    )
    runCatching { activity.startActivity(intent) }.onFailure { openAppSettings(activity) }
  }

  /** 是否小米 / Redmi / POCO（澎湃 OS 沿用 MIUI 的设置页） */
  private fun isXiaomi(): Boolean =
    Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
      Build.BRAND.equals("Redmi", ignoreCase = true) ||
      Build.BRAND.equals("POCO", ignoreCase = true)

  /**
   * 一键跳到系统里能给后台开权限的页面：
   * 小米 / 澎湃 OS 打开「省电策略」（可设为「无限制」），找不到时落到应用详情；
   * 其他系统打开应用详情，用户在「电池」里选择「不受限制」。
   */
  fun openBackgroundSettings(activity: Activity) {
    if (isXiaomi() && startSafely(activity, miuiPowerSettingsIntent(activity))) {
      return
    }
    openAppSettings(activity)
  }

  /** 小米 / 澎湃 OS 的省电策略页 */
  private fun miuiPowerSettingsIntent(activity: Activity): Intent = Intent().apply {
    component = ComponentName(
      "com.miui.powerkeeper",
      "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
    )
    putExtra("package_name", activity.packageName)
    putExtra("package_label", appLabel(activity))
  }

  /** 小米 / 澎湃 OS 的自启动管理页，非小米设备回落到应用详情 */
  fun openAutoStartSettings(activity: Activity): Boolean {
    val intent = Intent().apply {
      component = ComponentName(
        "com.miui.securitycenter",
        "com.miui.permcenter.autostart.AutoStartManagementActivity",
      )
    }
    if (startSafely(activity, intent)) {
      return true
    }
    openAppSettings(activity)
    return false
  }

  /** 通知设置页（Android 8+ 直达本应用通知设置） */
  fun openNotificationSettings(activity: Activity) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
    } else {
      Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${activity.packageName}"),
      )
    }
    if (!startSafely(activity, intent)) {
      openAppSettings(activity)
    }
  }

  fun openAppSettings(activity: Activity) {
    runCatching {
      activity.startActivity(
        Intent(
          Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
          Uri.parse("package:${activity.packageName}"),
        )
      )
    }
  }

  private fun startSafely(activity: Activity, intent: Intent): Boolean =
    runCatching { activity.startActivity(intent) }.isSuccess

  private fun appLabel(activity: Activity): String =
    try {
      val info = activity.packageManager.getApplicationInfo(activity.packageName, 0)
      activity.packageManager.getApplicationLabel(info).toString()
    } catch (e: Exception) {
      activity.packageName
    }

  /** 设置页入口右侧摘要 */
  fun statusSummary(context: Context): String {
    val battery = if (isIgnoringBatteryOptimizations(context)) "电池优化已关闭" else "电池优化未关闭"
    val notice = if (hasNotificationPermission(context)) "通知已开启" else "通知未开启"
    return "$battery · $notice"
  }
}

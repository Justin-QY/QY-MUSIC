package com.qymusic.app.sync

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import com.qymusic.app.R
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.DialogDevicePickerBinding
import com.qymusic.app.databinding.ItemSyncDeviceBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 跨设备同步的通用界面：设备行、设备选择面板、设备胶囊。
 *
 * 设置页「设备同步」和播放控件里的设备面板共用同一套设备行，样式保持一致。
 */
object SyncUi {

  /** 和设置页圆形图标底色一致（Apple 蓝的 10%） */
  private const val TINT_BG = 0x1A0071E3

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  private fun toast(context: Context, text: String) {
    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
  }

  /** 按平台选图标：手机 / 电脑 / 其他（音箱、电视等） */
  fun deviceIcon(platform: String?): Int = when (platform?.lowercase()) {
    "android", "ios", "phone", "mobile" -> R.drawable.ic_device_phone
    "windows", "mac", "macos", "linux", "desktop" -> R.drawable.ic_device_computer
    else -> R.drawable.ic_device_speaker
  }

  /** 某台设备的图标；没查到平台时，本机默认按手机算 */
  fun iconFor(deviceId: String?, snapshot: SyncSnapshot?): Int {
    val platform = snapshot?.devices?.firstOrNull { it.id == deviceId }?.platform
      ?: if (deviceId.isNullOrBlank() || deviceId == SPConfig.syncDeviceId()) "android" else ""
    return deviceIcon(platform)
  }

  private fun platformLabel(platform: String): String = when (platform.lowercase()) {
    "android" -> "Android"
    "ios" -> "iOS"
    "windows" -> "Windows"
    "mac", "macos" -> "Mac"
    "linux" -> "Linux"
    "" -> ""
    else -> platform
  }

  /** 主题色（圆形图标底、胶囊高亮都用它）；代码里取不到材质库的属性，从 appcompat 取 */
  private fun primary(view: View): Int =
    MaterialColors.getColor(view, androidx.appcompat.R.attr.colorPrimary)

  /**
   * 设备胶囊配色：本机出声时用淡淡的底色，别的设备出声时用主题色实底强调。
   * 底栏和播放页的胶囊共用。
   */
  fun styleChip(chip: View, icon: ImageView, label: TextView, remote: Boolean) {
    val primary = primary(chip)
    val content = if (remote) Color.WHITE else primary
    chip.background = android.graphics.drawable.GradientDrawable().apply {
      cornerRadius = 14f * chip.resources.displayMetrics.density
      setColor(if (remote) primary else TINT_BG)
    }
    chip.backgroundTintList = null
    label.setTextColor(content)
    icon.setColorFilter(content)
    chip.alpha = 1f
  }

  /** 播放器内嵌设备入口：保留点击区域，用图标和文字提示输出，不再加独立胶囊。 */
  fun stylePlayerDevice(view: View, icon: ImageView, label: TextView, remote: Boolean) {
    val color = if (remote) primary(view) else
      MaterialColors.getColor(view, com.google.android.material.R.attr.colorOnSurfaceVariant)
    icon.setColorFilter(color)
    label.setTextColor(color)
    view.contentDescription = "选择出声设备，当前：${label.text}"
  }

  /** 卡片里两行之间的分隔线，左边和文字对齐（颜色在 XML 里跟着主题走） */
  fun divider(parent: ViewGroup): View =
    LayoutInflater.from(parent.context).inflate(R.layout.view_sync_divider, parent, false)

  /**
   * 一行设备：图标 + 名称 + 平台，正在出声的那台高亮并标「正在出声」。
   *
   * @param onClick 为 null 时只是一行展示，不可点击
   */
  fun bindDeviceRow(
    parent: ViewGroup,
    device: SyncDevice,
    onClick: (() -> Unit)? = null,
  ): View {
    val row = ItemSyncDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    row.ivDeviceIcon.setImageResource(deviceIcon(device.platform))
    row.tvDeviceName.text = device.name.ifBlank { "未命名设备" }
    val self = device.id == SPConfig.syncDeviceId()
    row.tvDeviceStatus.text = listOfNotNull(
      platformLabel(device.platform.trim()).takeIf { it.isNotEmpty() },
      "本机".takeIf { self },
    ).joinToString(" · ")

    val view = row.root
    if (device.active) {
      // 正在出声：图标圆底换成主题色，右侧显示「正在出声」
      row.deviceIconBg.backgroundTintList = ColorStateList.valueOf(primary(view))
      row.ivDeviceIcon.setColorFilter(Color.WHITE)
      row.tvDeviceActive.isVisible = true
      row.ivDeviceChevron.isVisible = false
    }
    if (onClick != null) {
      view.setOnClickListener { onClick() }
    } else {
      view.isClickable = false
      view.isFocusable = false
      row.ivDeviceChevron.isVisible = false
    }
    return view
  }

  /**
   * 选择由哪台设备出声（类似 Spotify Connect 的设备面板）。
   *
   * 点某台设备后，声音从那台设备出来，其余设备只做遥控。
   */
  fun showDevicePicker(context: Context) {
    if (!SPConfig.isAccountLoggedIn()) {
      toast(context, "请先在「设置 → 设备同步」里登录账号")
      return
    }
    val snapshot = SyncRepository.snapshot.value
    if (!SyncRepository.isJoined || snapshot == null) {
      toast(context, "正在连接同步服务，请稍后再试")
      return
    }

    val view = DialogDevicePickerBinding.inflate(LayoutInflater.from(context))
    val dialog = Dialog(context)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    dialog.setContentView(view.root)
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      setGravity(Gravity.BOTTOM)
      setLayout(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
      )
      setDimAmount(0.45f)
    }

    val devices = snapshot.devices.filter { snapshot.serverTime - it.lastSeen < 45_000L }
    view.tvPickerEmpty.isVisible = devices.isEmpty()
    devices.forEachIndexed { index, device ->
      if (index > 0) {
        view.deviceList.addView(divider(view.deviceList))
      }
      val row = bindDeviceRow(view.deviceList, device) {
        dialog.dismiss()
        if (!device.active) {
          scope.launch { SyncRepository.selectOutput(device.id) }
        }
      }
      view.deviceList.addView(row)
    }
    view.btnPickerCancel.setOnClickListener { dialog.dismiss() }
    dialog.show()
  }
}

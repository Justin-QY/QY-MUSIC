package com.qymusic.app.sync

import android.content.Context
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.qymusic.app.config.SPConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 同步相关的通用弹窗：底栏、播放页、设置页共用。
 */
object SyncUi {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  private fun toast(context: Context, text: String) {
    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
  }

  /**
   * 选择由哪台设备出声（Spotify Connect 那种）。
   *
   * 选中的设备变成出声设备，其余设备只做遥控。
   */
  fun showDevicePicker(context: Context) {
    if (!SPConfig.isAccountLoggedIn()) {
      toast(context, "请先在「设置 → 设备同步」里登录账号")
      return
    }
    if (!SyncRepository.isJoined) {
      toast(context, "正在连接同步服务，请稍后再试")
      return
    }
    val snapshot = SyncRepository.snapshot.value
    if (snapshot == null || snapshot.devices.isEmpty()) {
      toast(context, "还没有设备接入，登录同一个账号即可")
      return
    }

    val devices = snapshot.devices
    val labels = devices.map { device ->
      buildString {
        append(device.name.ifBlank { "未命名设备" })
        if (device.platform.isNotBlank()) {
          append("（${device.platform}）")
        }
        if (device.id == SyncRepository.deviceId) {
          append(" 本机")
        }
        if (device.active) {
          append(" 正在出声")
        }
      }
    }.toTypedArray()
    val checked = devices.indexOfFirst { it.active }

    MaterialAlertDialogBuilder(context)
      .setTitle("选择出声设备")
      .setSingleChoiceItems(labels, checked) { dialog, which ->
        val target = devices.getOrNull(which) ?: return@setSingleChoiceItems
        dialog.dismiss()
        if (target.active) {
          return@setSingleChoiceItems
        }
        scope.launch { SyncRepository.selectOutput(target.id) }
      }
      .setNegativeButton("取消", null)
      .show()
  }
}

package com.qymusic.app.ui.fragment.setting

import android.graphics.Color
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drake.tooltip.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.qymusic.app.R
import com.qymusic.app.base.BaseMusicAppbarFragment
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentDeviceSyncBinding
import com.qymusic.app.sync.SyncRepository
import com.qymusic.app.sync.SyncUi
import com.qymusic.app.ui.dialog.AccountSheet
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DeviceSyncFragment : BaseMusicAppbarFragment<FragmentDeviceSyncBinding>(R.layout.fragment_device_sync) {
  private var changingOutput = false

  override fun initView() {
    baseContentBinding.root.setBackgroundResource(R.drawable.bg_settings_glass)
    baseContentBinding.appbar.setBackgroundColor(Color.TRANSPARENT)
    baseContentBinding.toolbar.setBackgroundColor(Color.TRANSPARENT)
    binding.itemAccount.setOnClickListener { AccountSheet.show(this) }
    binding.itemLogout.setOnClickListener { confirmLogout() }
    binding.btnReconnect.setOnClickListener {
      viewLifecycleOwner.lifecycleScope.launch { SyncRepository.reconnect(requireContext().applicationContext) }
    }
    viewLifecycleOwner.lifecycleScope.launch {
      viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch { SyncRepository.snapshot.collect { render() } }
        launch { SyncRepository.connection.collect { render() } }
        launch {
          while (isActive) {
            SyncRepository.ensureAttached(requireContext().applicationContext)
            SyncRepository.poll()
            render()
            delay(5000)
          }
        }
      }
    }
  }

  override fun initData() = render()

  private fun render() {
    if (!isAdded || view == null) return
    val loggedIn = SPConfig.isAccountLoggedIn()
    val connection = SyncRepository.connection.value
    val snapshot = SyncRepository.snapshot.value
    binding.tvAccountTitle.text = if (loggedIn) SPConfig.accountEmail() else "登录 / 注册"
    binding.tvAccountSubtitle.text = if (loggedIn) "QY 账号 · 点击管理账号" else "登录后自动发现你的其他设备"
    binding.connectedContent.isVisible = loggedIn
    binding.btnReconnect.isEnabled = !connection.connecting
    binding.tvConnectionTitle.text = when {
      connection.connecting -> "正在连接"
      connection.error != null -> "连接需要恢复"
      snapshot != null -> "设备已连接"
      else -> "等待连接"
    }
    val devices = snapshot?.devices.orEmpty().filter { it.id == SyncRepository.deviceId ||
      (snapshot!!.serverTime - it.lastSeen).coerceAtLeast(0) < 45_000L }
      .sortedWith(compareByDescending<com.qymusic.app.sync.SyncDevice> { it.active }.thenBy { it.name })
    binding.tvConnectionDetail.text = connection.error ?: when {
      snapshot == null -> "正在查找同一账号下的设备"
      devices.size < 2 -> "本机已就绪。打开电脑端并登录相同账号，即可相互控制。"
      else -> "${devices.size} 台设备在线 · 当前由${SyncRepository.activeDeviceName() ?: "所选设备"}出声"
    }
    binding.deviceList.removeAllViews()
    binding.tvDevicesEmpty.isVisible = devices.isEmpty()
    devices.forEachIndexed { index, device ->
      if (index > 0) binding.deviceList.addView(SyncUi.divider(binding.deviceList))
      binding.deviceList.addView(SyncUi.bindDeviceRow(binding.deviceList, device) {
        if (!device.active && !changingOutput) {
          changingOutput = true
          viewLifecycleOwner.lifecycleScope.launch {
            try {
              if (SyncRepository.selectOutput(device.id) == null) toast("切换失败，请检查设备连接")
            } finally { changingOutput = false; render() }
          }
        }
      })
    }
  }

  private fun confirmLogout() {
    MaterialAlertDialogBuilder(requireContext())
      .setTitle("退出 QY 账号？")
      .setMessage("这台设备将断开同步，其他设备仍可继续播放。")
      .setNegativeButton("取消", null)
      .setPositiveButton("退出") { _, _ ->
        viewLifecycleOwner.lifecycleScope.launch {
          SyncRepository.leave(logout = true)
          render()
          toast("已退出登录")
        }
      }.show()
  }
}

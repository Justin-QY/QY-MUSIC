package com.qymusic.app.ui.fragment.setting

import android.graphics.Color
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.drake.engine.utils.dp
import com.drake.tooltip.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.qymusic.app.R
import com.qymusic.app.account.*
import com.qymusic.app.base.BaseMusicAppbarFragment
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentDeviceSyncBinding
import com.qymusic.app.ui.dialog.AccountSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DeviceSyncFragment : BaseMusicAppbarFragment<FragmentDeviceSyncBinding>(R.layout.fragment_device_sync) {
  private var exportBytes: ByteArray? = null
  private var busy = false
  private val exportFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
    val bytes = exportBytes
    exportBytes = null
    if (uri != null && bytes != null) runTask {
      withContext(Dispatchers.IO) { requireContext().contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("文件无法写入") }
      "脚本与密钥已导出"
    }
  }
  private val importFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri != null) passwordDialog("输入备份密码", false) { password ->
      runTask {
        val payload = withContext(Dispatchers.IO) {
          val bytes = requireContext().contentResolver.openInputStream(uri)?.use { it.readBytesLimited(BackupRepository.MAX_BYTES) } ?: error("文件无法读取")
          try { BackupRepository.decrypt(bytes,password.toCharArray()) } finally { bytes.fill(0) }
        }
        confirmRestore(payload)
        "已读取备份，确认后恢复"
      }
    }
  }

  override fun initView() {
    baseContentBinding.root.setBackgroundResource(R.drawable.bg_settings_glass)
    baseContentBinding.appbar.setBackgroundColor(Color.TRANSPARENT)
    baseContentBinding.toolbar.setBackgroundColor(Color.TRANSPARENT)
    binding.itemAccount.setOnClickListener { if (SPConfig.isAccountLoggedIn()) showAccountMenu() else AccountSheet.show(this) }
    binding.itemLogout.setOnClickListener { confirmDanger("退出当前账号", "将断开本机同步并清除本机平台登录状态。云端备份会保留。", "退出") { runTask { AccountRepository.logout(); render(); "已退出当前账号" } } }
    binding.btnExport.setOnClickListener { passwordDialog("设置备份密码", true) { password -> runTask {
      val payload = BackupRepository.snapshot(requireContext())
      exportBytes = withContext(Dispatchers.IO) { BackupRepository.encrypt(payload,password.toCharArray()) }
      exportFile.launch("QY-MUSIC-${java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.CHINA).format(java.util.Date())}.qybackup")
      "请选择备份文件保存位置，请妥善保存备份密码"
    } } }
    binding.btnImport.setOnClickListener { importFile.launch(arrayOf("*/*")) }
    binding.btnCloudUpload.setOnClickListener { requireLogin { runTask {
      val token = SPConfig.accountToken()
      val payload = BackupRepository.snapshot(requireContext())
      val existing = BackupRepository.info()
      confirm("上传云端副本", "${payload.scripts.size} 个脚本，自定义密钥${if (payload.thirdPartyKey.isBlank()) "未设置" else "已设置"}。将替换当前账号的云端副本。") {
        runTask { sameAccount(token); BackupRepository.upload(payload,existing.version); "云端副本已上传" }
      }
      "请确认备份内容"
    } } }
    binding.btnCloudRestore.setOnClickListener { requireLogin { runTask {
      val token = SPConfig.accountToken()
      val snapshot = BackupRepository.download()
      sameAccount(token)
      val payload = snapshot.payload ?: error("账号中还没有脚本与密钥备份")
      confirmRestore(payload, token)
      "云端备份读取完成"
    } } }
    binding.btnCloudDelete.setOnClickListener { requireLogin { confirmDanger("删除云端副本", "仅删除当前账号中的脚本和自定义密钥副本，本机文件、配置与平台登录状态保留。", "删除") { runTask { BackupRepository.delete(); "云端副本已删除" } } } }
    binding.btnCookieUpload.setOnClickListener { requireLogin {
      val token = SPConfig.accountToken()
      val list = CredentialSync.localCredentials()
      if (list.isEmpty()) { toast("本机还没有已登录的平台"); return@requireLogin }
      confirm("上传平台登录", list.joinToString("\n") { "${SPConfig.platformLabel(it.platform)} · ${it.nickname}" } + "\n将更新这些平台的云端登录状态。") {
        runTask { sameAccount(token); CredentialSync.backupNow(); "平台登录已上传" }
      }
    } }
    binding.btnCookieRestore.setOnClickListener { requireLogin { runTask {
      val token = SPConfig.accountToken()
      val list = AccountRepository.credentials().filter { it.cookie.isNotBlank() }
      sameAccount(token)
      check(list.isNotEmpty()) { "云端没有平台登录状态" }
      confirm("同步平台登录", list.joinToString("\n") { "${SPConfig.platformLabel(it.platform)} · ${it.nickname}" } + "\n将替换这些平台的本机登录状态；失效时需重新登录。") {
        runTask { sameAccount(token); CredentialSync.restoreNow(list,token); "已同步到本机，请在云端页检查登录状态" }
      }
      "已读取云端平台列表"
    } } }
    binding.btnDevices.setOnClickListener { showDevices() }
    render()
  }
  override fun initData() = Unit
  override fun onResume() { super.onResume(); render() }
  override fun onDestroyView() { exportBytes?.fill(0); exportBytes=null; super.onDestroyView() }
  private fun render() {
    if (view == null) return
    val loggedIn = SPConfig.isAccountLoggedIn()
    binding.tvAccountTitle.text = if (loggedIn) SPConfig.accountEmail() else "尚未登录"
    binding.itemAccount.text = if (loggedIn) "账号设置" else "登录 / 注册"
    binding.groupDeviceManagement.isVisible = loggedIn
    binding.itemLogout.isVisible = loggedIn
  }
  private fun requireLogin(action: () -> Unit) { if (SPConfig.isAccountLoggedIn()) action() else AccountSheet.show(this) }
  private fun sameAccount(token: String) { check(token.isNotBlank() && token == SPConfig.accountToken()) { "账号已变更，请重试" } }
  private fun confirm(title: String, message: String, action: () -> Unit) {
    showConfirm(title, message, "确认", false, action)
  }
  private fun confirmDanger(title: String, message: String, positiveText: String, action: () -> Unit) {
    showConfirm(title, message, positiveText, true, action)
  }
  private fun showConfirm(title: String, message: String, positiveText: String, danger: Boolean, action: () -> Unit) {
    val dialog = MaterialAlertDialogBuilder(requireContext())
      .setTitle(title)
      .setMessage(message)
      .setNegativeButton("取消", null)
      .setPositiveButton(positiveText, null)
      .create()
    dialog.setOnShowListener {
      dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).apply {
        if (danger) setTextColor(Color.parseColor("#B3261E"))
        setOnClickListener { dialog.dismiss(); action() }
      }
    }
    dialog.show()
  }
  private fun confirmRestore(payload: BackupPayload, token: String? = null) {
    confirm("恢复脚本与密钥", "备份含 ${payload.scripts.size} 个脚本，自定义密钥${if (payload.thirdPartyKey.isBlank()) "未设置" else "已设置"}。将替换本机脚本与自定义密钥，建议先导出当前配置。") {
      runTask { token?.let { sameAccount(it) }; BackupRepository.restore(requireContext(),payload); "脚本与密钥已恢复到本机" }
    }
  }
  private fun runTask(action: suspend () -> String) {
    if (busy) { toast("上一项操作尚未结束"); return }
    busy = true
    binding.tvBackupStatus.text = "正在处理…"
    viewLifecycleOwner.lifecycleScope.launch {
      try { binding.tvBackupStatus.text = action() }
      catch (e: CancellationException) { throw e }
      catch (e: Exception) { binding.tvBackupStatus.text = e.message ?: "操作失败，请稍后重试" }
      finally { busy=false; render() }
    }
  }
  private fun passwordInput(hint: String) = EditText(requireContext()).apply {
    this.hint=hint; inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setSingleLine()
  }
  private fun passwordDialog(title: String, repeat: Boolean, submit: (String) -> Unit) {
    val fields = LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL; setPadding(24.dp,8.dp,24.dp,0) }
    val first=passwordInput("备份密码（8–128 位）"); fields.addView(first)
    val second=passwordInput("再次输入备份密码"); if(repeat) fields.addView(second)
    val dialog=MaterialAlertDialogBuilder(requireContext()).setTitle(title).setView(fields).setNegativeButton("取消",null).setPositiveButton("继续",null).create()
    dialog.setOnShowListener { dialog.getButton(-1).setOnClickListener {
      val password=first.text.toString()
      if(password.length !in 8..128) { first.error="密码需为 8–128 位"; return@setOnClickListener }
      if(repeat && password!=second.text.toString()) { second.error="两次密码不一致"; return@setOnClickListener }
      first.text.clear(); second.text.clear(); dialog.dismiss(); submit(password)
    } }; dialog.show()
  }
  private fun showAccountMenu() {
    com.qymusic.app.widget.GlassDropdown.show(binding.itemAccount, listOf("修改密码","注销账号")) { which ->
      if(which==0) changePassword() else {
        val input=passwordInput("当前 QY 账号密码")
        MaterialAlertDialogBuilder(requireContext()).setTitle("注销账号").setMessage("将删除账号、所有登录会话、云端脚本备份和平台登录凭据。此操作不可恢复。").setView(input).setNegativeButton("取消",null).setPositiveButton("注销") { _,_ ->
          val password=input.text.toString(); input.text.clear(); runTask { AccountRepository.deleteAccount(password); "账号已注销" }
        }.show()
      }
    }
  }
  private fun changePassword() {
    requireLogin {
      val fields=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL; setPadding(24.dp,8.dp,24.dp,0) }
      val old=passwordInput("原密码"); val next=passwordInput("新密码（6–64 位）"); val repeat=passwordInput("确认新密码")
      listOf(old,next,repeat).forEach { fields.addView(it) }
      val dialog=MaterialAlertDialogBuilder(requireContext()).setTitle("修改密码").setMessage("修改后所有登录设备都会退出，需要用新密码重新登录。").setView(fields).setNegativeButton("取消",null).setPositiveButton("修改",null).create()
      dialog.setOnShowListener { dialog.getButton(-1).setOnClickListener {
        val a=old.text.toString(); val b=next.text.toString()
        if(b.length !in 6..64 || b!=repeat.text.toString()) { repeat.error="请检查新密码长度及两次输入"; return@setOnClickListener }
        dialog.dismiss(); runTask { AccountRepository.changePassword(a,b); "密码已修改，请重新登录" }
      } }; dialog.show()
    }
  }
  private fun showDevices() { requireLogin { runTask {
    val token=SPConfig.accountToken(); val devices=BackupRepository.devices(); sameAccount(token)
    if(devices.isEmpty()) error("暂无登录设备")
    val labels=devices.map { "${it.name.ifBlank { "未命名设备" }}${if(it.current) " · 本机" else ""}\n${it.platform} · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.lastSeen))}" }.toTypedArray()
    com.qymusic.app.widget.GlassDropdown.show(binding.btnDevices, labels.toList()) { index ->
      val device=devices[index]
      confirmDanger("退出这台设备", "${device.name.ifBlank { "未命名设备" }} 将失去账号访问权限及播放控制权限。", "退出") { runTask {
        sameAccount(token); BackupRepository.revoke(device.id)
        if(device.current) AccountRepository.logoutLocal()
        "已退出所选设备"
      } }
    }
    "${devices.size} 个登录会话"
  } } }
  private fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val out=java.io.ByteArrayOutputStream(); val buffer=ByteArray(8192)
    while(true) { val size=read(buffer); if(size<0)break; require(out.size()+size<=limit) { "备份文件过大" }; out.write(buffer,0,size) }
    return out.toByteArray()
  }
}

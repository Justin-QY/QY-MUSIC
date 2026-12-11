package com.qymusic.app.ui.fragment.setting

import android.content.DialogInterface
import android.graphics.Color
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.text.HtmlCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.drake.engine.utils.dp
import com.drake.tooltip.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.color.MaterialColors
import com.qymusic.app.R
import com.qymusic.app.account.*
import com.qymusic.app.base.BaseMusicAppbarFragment
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.DialogDeleteAccountBinding
import com.qymusic.app.databinding.FragmentDeviceSyncBinding
import com.qymusic.app.sync.SyncRepository
import com.qymusic.app.sync.normalizeDeviceName
import com.qymusic.app.ui.dialog.AccountSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
      "本地数据已导出"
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
        "QY 音乐数据已读取，确认后加载"
      }
    }
  }

  override fun initView() {
    baseContentBinding.root.setBackgroundResource(R.drawable.bg_settings_glass)
    baseContentBinding.appbar.setBackgroundColor(Color.TRANSPARENT)
    baseContentBinding.toolbar.setBackgroundColor(Color.TRANSPARENT)
    binding.btnAccountAction.setOnClickListener {
      if (SPConfig.isAccountLoggedIn()) {
        confirmDanger(
          "退出此账号",
          "将退出本机 QY 账号并清除本机平台登录状态，云端数据会保留。",
          "退出",
        ) {
          runTask { AccountRepository.logout(); render(); "已退出此账号" }
        }
      } else {
        AccountSheet.show(this)
      }
    }
    binding.groupDeleteAccount.setOnClickListener { showDeleteAccount() }
    binding.btnExport.setOnClickListener { passwordDialog("设置备份密码", true) { password -> runTask {
      val payload = BackupRepository.snapshot(requireContext())
      exportBytes = withContext(Dispatchers.IO) { BackupRepository.encrypt(payload,password.toCharArray()) }
      exportFile.launch("QY-MUSIC-${java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.CHINA).format(java.util.Date())}.qybackup")
      "请选择本地数据文件保存位置，并妥善保存备份密码"
    } } }
    binding.btnImport.setOnClickListener { importFile.launch(arrayOf("*/*")) }
    binding.btnCloudUpload.setOnClickListener { requireLogin { runTask {
      val token = SPConfig.accountToken()
      val local = BackupRepository.snapshot(requireContext())
      val payload = local.cloudCopy()
      val existing = BackupRepository.info()
      confirm(
        "上传云端数据",
        "将上传 ${payload.scripts.size} 个脚本、" +
          "平台登录${credentialSummary(local.credentials)}。云端原有数据会被替换。",
      ) {
        runTask { sameAccount(token); BackupRepository.upload(payload,existing.version); CredentialSync.backupNow(); "云端数据已上传" }
      }
      "请确认上传内容"
    } } }
    binding.btnCloudLoad.setOnClickListener { requireLogin { runTask {
      val token = SPConfig.accountToken()
      val snapshot = BackupRepository.download()
      val credentials = AccountRepository.credentials().filter { it.cookie.isNotBlank() }
      sameAccount(token)
      check(snapshot.payload != null || credentials.isNotEmpty()) { "云端还没有可加载的数据" }
      confirmCloudRestore(snapshot.payload, credentials, token)
      "云端数据读取完成"
    } } }
    binding.btnDevices.setOnClickListener { showDevices() }
    binding.btnEditDeviceName.setOnClickListener { editDeviceName() }
    render()
  }
  override fun initData() = Unit
  override fun onResume() { super.onResume(); render() }
  override fun onDestroyView() { exportBytes?.fill(0); exportBytes=null; super.onDestroyView() }
  private fun render() {
    if (view == null) return
    val loggedIn = SPConfig.isAccountLoggedIn()
    binding.tvAccountTitle.text = if (loggedIn) SPConfig.accountEmail() else "尚未登录"
    binding.btnAccountAction.text = if (loggedIn) "退出此账号" else "登录 / 注册"
    binding.btnAccountAction.setTextColor(
      if (loggedIn) ContextCompat.getColor(requireContext(), R.color.qy_danger)
      else MaterialColors.getColor(binding.btnAccountAction, androidx.appcompat.R.attr.colorPrimary)
    )
    binding.tvCloudState.text = if (loggedIn) "脚本与平台登录" else "登录 QY 账号后可用"
    binding.tvDeviceSummary.text = "本机：${SyncRepository.deviceName(requireContext())}"
    binding.groupDeviceManagement.isVisible = loggedIn
    binding.groupDeleteAccount.isVisible = loggedIn
    binding.btnExport.isEnabled = !busy
    binding.btnImport.isEnabled = !busy
    binding.btnCloudUpload.isEnabled = loggedIn && !busy
    binding.btnCloudLoad.isEnabled = loggedIn && !busy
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
    val loginSummary = if (payload.schema >= 2) credentialSummary(payload.credentials) else "未包含"
    confirm(
      "加载本地数据",
      "将加载 ${payload.scripts.size} 个脚本、平台登录${loginSummary}。本机对应数据会被替换。",
    ) {
      runTask { token?.let { sameAccount(it) }; BackupRepository.restore(requireContext(),payload); "本地数据已加载" }
    }
  }

  private fun confirmCloudRestore(
    payload: BackupPayload?,
    credentials: List<CredentialDto>,
    token: String,
  ) {
    val scriptCount = payload?.scripts?.size ?: 0
    val restorePayload = payload?.copy(schema = 2, credentials = credentials)
    confirm(
      "加载云端数据",
      "将加载 $scriptCount 个脚本、平台登录${credentialSummary(credentials)}。本机对应数据会被替换。",
    ) {
      runTask {
        sameAccount(token)
        if (restorePayload != null) {
          BackupRepository.restore(requireContext(), restorePayload)
        } else {
          CredentialSync.restoreNow(credentials, token)
        }
        "云端数据已加载"
      }
    }
  }

  private fun showDeleteAccount() = requireLogin {
    val dialogBinding = DialogDeleteAccountBinding.inflate(layoutInflater)
    val email = SPConfig.accountEmail()
    var cooldownJob: Job? = null
    var codeRequest: Job? = null
    var submitting = false
    dialogBinding.tvDeleteEmail.text = email

    val dialog = MaterialAlertDialogBuilder(requireContext())
      .setTitle("注销账号")
      .setView(dialogBinding.root)
      .setNegativeButton("取消", null)
      .setPositiveButton("永久注销", null)
      .create()

    fun showError(message: String) {
      dialogBinding.tvDeleteError.text = message
      dialogBinding.tvDeleteError.isVisible = true
    }

    fun clearError() {
      dialogBinding.tvDeleteError.isVisible = false
    }

    fun updateSubmit() {
      if (!dialog.isShowing) return
      val password = dialogBinding.etDeletePassword.text?.toString().orEmpty()
      val code = dialogBinding.etDeleteCode.text?.toString().orEmpty()
      dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled =
        !submitting &&
          password.length >= 6 &&
          code.length == 6 &&
          dialogBinding.cbDeleteTerms.isChecked &&
          dialogBinding.cbDeleteDisclaimer.isChecked
    }

    fun setSubmitting(value: Boolean) {
      submitting = value
      dialogBinding.etDeletePassword.isEnabled = !value
      dialogBinding.etDeleteCode.isEnabled = !value
      dialogBinding.cbDeleteTerms.isEnabled = !value
      dialogBinding.cbDeleteDisclaimer.isEnabled = !value
      dialogBinding.btnDeleteSendCode.isEnabled = !value && cooldownJob == null
      dialog.getButton(DialogInterface.BUTTON_NEGATIVE).isEnabled = !value
      dialog.setCancelable(!value)
      updateSubmit()
    }

    fun startCooldown() {
      cooldownJob?.cancel()
      cooldownJob = viewLifecycleOwner.lifecycleScope.launch {
        var left = 60
        while (left > 0) {
          dialogBinding.btnDeleteSendCode.text = "${left}s 后重发"
          dialogBinding.btnDeleteSendCode.isEnabled = false
          delay(1000)
          left--
        }
        dialogBinding.btnDeleteSendCode.text = "获取验证码"
        dialogBinding.btnDeleteSendCode.isEnabled = !submitting
        cooldownJob = null
      }
    }

    dialogBinding.etDeletePassword.doAfterTextChanged { clearError(); updateSubmit() }
    dialogBinding.etDeleteCode.doAfterTextChanged { clearError(); updateSubmit() }
    dialogBinding.cbDeleteTerms.setOnCheckedChangeListener { _, _ -> clearError(); updateSubmit() }
    dialogBinding.cbDeleteDisclaimer.setOnCheckedChangeListener { _, _ -> clearError(); updateSubmit() }
    dialogBinding.btnOpenTerms.setOnClickListener {
      showDocument(
        "用户协议与隐私政策",
        getString(R.string.terms_content) + "<br><br>" + getString(R.string.privacy_content),
      )
    }
    dialogBinding.btnOpenDisclaimer.setOnClickListener {
      showDocument("免责声明", getString(R.string.disclaimer_content))
    }
    dialogBinding.btnDeleteSendCode.setOnClickListener {
      clearError()
      dialogBinding.btnDeleteSendCode.isEnabled = false
      codeRequest = viewLifecycleOwner.lifecycleScope.launch {
        try {
          AccountRepository.sendCode(email, "delete")
          toast("验证码已发送，请查收邮件")
          startCooldown()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          showError(e.message ?: "验证码发送失败")
          dialogBinding.btnDeleteSendCode.isEnabled = !submitting
        }
      }
    }

    dialog.setOnShowListener {
      dialog.getButton(DialogInterface.BUTTON_POSITIVE).apply {
        setTextColor(ContextCompat.getColor(requireContext(), R.color.qy_danger))
        setOnClickListener {
          val password = dialogBinding.etDeletePassword.text?.toString().orEmpty()
          val code = dialogBinding.etDeleteCode.text?.toString().orEmpty()
          if (!dialogBinding.cbDeleteTerms.isChecked || !dialogBinding.cbDeleteDisclaimer.isChecked) {
            showError("请先同意用户协议、隐私政策和免责声明")
            return@setOnClickListener
          }
          if (password.length < 6) {
            showError("请输入当前账号密码")
            return@setOnClickListener
          }
          if (code.length != 6) {
            showError("请输入 6 位邮箱验证码")
            return@setOnClickListener
          }
          clearError()
          setSubmitting(true)
          viewLifecycleOwner.lifecycleScope.launch {
            runCatching { AccountRepository.deleteAccount(password, code) }
              .onSuccess {
                dialog.dismiss()
                render()
                toast("账号已注销")
              }
              .onFailure {
                showError(it.message ?: "注销失败，请稍后重试")
                setSubmitting(false)
              }
          }
        }
      }
      updateSubmit()
    }
    dialog.setOnDismissListener {
      cooldownJob?.cancel()
      codeRequest?.cancel()
    }
    dialog.show()
  }

  private fun showDocument(title: String, content: String) {
    MaterialAlertDialogBuilder(requireContext())
      .setTitle(title)
      .setMessage(HtmlCompat.fromHtml(content, HtmlCompat.FROM_HTML_MODE_LEGACY))
      .setPositiveButton("关闭", null)
      .show()
  }

  private fun credentialSummary(credentials: List<CredentialDto>): String =
    if (credentials.isEmpty()) "无" else credentials.joinToString("、") {
      SPConfig.platformLabel(it.platform)
    }
  private fun runTask(action: suspend () -> String) {
    if (busy) { toast("上一项操作尚未结束"); return }
    busy = true
    render()
    viewLifecycleOwner.lifecycleScope.launch {
      try {
        action().takeIf { it.isNotBlank() }?.let(::toast)
      }
      catch (e: CancellationException) { throw e }
      catch (e: Exception) { toast(e.message ?: "操作失败，请稍后重试") }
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
    ""
  } } }

  private fun editDeviceName() = requireLogin {
    val input = EditText(requireContext()).apply {
      inputType = InputType.TYPE_CLASS_TEXT
      setSingleLine()
      hint = "设备名称"
      filters = arrayOf(android.text.InputFilter.LengthFilter(40))
      setText(SyncRepository.deviceName(requireContext()))
      setSelection(text.length)
      setPadding(24.dp, 8.dp, 24.dp, 0)
    }
    val dialog = MaterialAlertDialogBuilder(requireContext())
      .setTitle("设备名称")
      .setView(input)
      .setNegativeButton("取消", null)
      .setPositiveButton("保存", null)
      .create()
    dialog.setOnShowListener {
      dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
        val name = normalizeDeviceName(input.text?.toString().orEmpty())
        if (name == null) {
          input.error = "请输入 1–40 个字符"
          return@setOnClickListener
        }
        dialog.dismiss()
        runTask {
          SPConfig.saveSyncDeviceName(name)
          SyncRepository.reconnect(requireContext())
          render()
          "设备名称已更新"
        }
      }
    }
    dialog.show()
    input.requestFocus()
  }

  private fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val out=java.io.ByteArrayOutputStream(); val buffer=ByteArray(8192)
    while(true) { val size=read(buffer); if(size<0)break; require(out.size()+size<=limit) { "备份文件过大" }; out.write(buffer,0,size) }
    return out.toByteArray()
  }
}

package com.qymusic.app.ui.dialog

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.core.text.HtmlCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.drake.tooltip.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.qymusic.app.R
import com.qymusic.app.account.AccountRepository
import com.qymusic.app.account.CredentialSync
import com.qymusic.app.databinding.DialogAccountBinding
import com.qymusic.app.sync.SyncRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * QY 账号登录 / 注册 / 找回密码。
 *
 * 与桌面版使用同一套单列表单：标题随模式切换，登录页通过“忘记密码”进入重置，
 * 注册页通过底部“创建账户”进入，不再使用占空间的顶部三段切换。
 */
object AccountSheet {

  private const val MODE_LOGIN = 0
  private const val MODE_REGISTER = 1
  private const val MODE_RESET = 2

  private const val COOLDOWN_SECONDS = 60

  private var current: Dialog? = null

  fun show(host: Fragment) {
    if (current?.isShowing == true) return

    val context = host.requireContext()
    val view = DialogAccountBinding.inflate(host.layoutInflater)
    val dialog = Dialog(context)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    dialog.setContentView(view.root)
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(0.68f)
      setGravity(Gravity.CENTER)
      setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    val scope = host.viewLifecycleOwner.lifecycleScope
    var mode = MODE_LOGIN
    var busy = false
    var cooldownJob: Job? = null

    fun showError(message: String) {
      view.tvAccountError.text = message
      view.tvAccountError.isVisible = true
    }

    fun clearError() {
      view.tvAccountError.isVisible = false
    }

    fun securityReady(): Boolean = view.securityCode.isValid(view.etSecurity.text)

    fun updateSubmitState() {
      val email = view.etEmail.text?.toString()?.trim().orEmpty()
      val password = view.etPassword.text?.toString().orEmpty()
      val emailCode = view.etCode.text?.toString()?.trim().orEmpty()
      val emailCodeReady = mode == MODE_LOGIN ||
        (emailCode.length == 6 && emailCode.all(Char::isDigit))
      val securityComplete = view.etSecurity.text?.toString()?.trim()?.length == 4
      val securityValid = securityReady()
      view.tvSecurityError.isVisible = securityComplete && !securityValid
      view.btnAccountSubmit.isEnabled = !busy &&
        view.checkTerms.isChecked &&
        email.isNotBlank() &&
        password.length in 6..64 &&
        emailCodeReady &&
        securityValid
    }

    fun clearEditableFields() {
      view.etPassword.text?.clear()
      view.etCode.text?.clear()
      view.etSecurity.text?.clear()
      view.tvSecurityError.isVisible = false
      view.securityCode.refresh()
      updateSubmitState()
    }

    fun applyMode() {
      view.groupCode.isVisible = mode != MODE_LOGIN
      view.btnForgotPassword.isVisible = mode == MODE_LOGIN
      view.tvAccountTitle.text = when (mode) {
        MODE_LOGIN -> "账户登录"
        MODE_REGISTER -> "账户注册"
        else -> "找回密码"
      }
      view.tvPasswordLabel.text = if (mode == MODE_RESET) "新密码" else "密码"
      view.btnAccountSubmit.text = when (mode) {
        MODE_LOGIN -> "登录"
        MODE_REGISTER -> "注册并登录"
        else -> "重置密码"
      }
      when (mode) {
        MODE_REGISTER -> {
          view.tvSwitchHint.text = "已有账户"
          view.btnSwitchMode.text = "直接登录"
        }
        MODE_RESET -> {
          view.tvSwitchHint.text = "想起密码了"
          view.btnSwitchMode.text = "返回登录"
        }
        else -> {
          view.tvSwitchHint.text = "新用户"
          view.btnSwitchMode.text = "创建账户"
        }
      }
      clearError()
      updateSubmitState()
    }

    fun switchMode(target: Int) {
      mode = target
      clearEditableFields()
      applyMode()
    }

    fun showTerms() {
      val content = host.getString(R.string.terms_content) +
        "<br><br>" + host.getString(R.string.privacy_content)
      MaterialAlertDialogBuilder(context)
        .setTitle("用户协议和隐私政策")
        .setMessage(
          HtmlCompat.fromHtml(content, HtmlCompat.FROM_HTML_MODE_LEGACY),
        )
        .setPositiveButton("关闭", null)
        .show()
    }

    fun startCooldown() {
      cooldownJob?.cancel()
      cooldownJob = scope.launch {
        var left = COOLDOWN_SECONDS
        while (left > 0) {
          view.btnSendCode.text = "${left}s 后重发"
          view.btnSendCode.isEnabled = false
          delay(1000)
          left--
        }
        view.btnSendCode.text = "获取验证码"
        view.btnSendCode.isEnabled = !busy
        cooldownJob = null
      }
    }

    view.etEmail.doAfterTextChanged { clearError(); updateSubmitState() }
    view.etPassword.doAfterTextChanged { clearError(); updateSubmitState() }
    view.etCode.doAfterTextChanged { clearError(); updateSubmitState() }
    view.etSecurity.doAfterTextChanged { editable ->
      val original = editable?.toString().orEmpty()
      val normalized = original.uppercase()
        .filter(Char::isLetterOrDigit)
        .take(4)
      if (normalized != original) {
        editable?.replace(0, editable.length, normalized)
        return@doAfterTextChanged
      }
      clearError()
      updateSubmitState()
    }
    view.checkTerms.setOnCheckedChangeListener { _, _ -> clearError(); updateSubmitState() }
    view.securityCode.setOnClickListener {
      view.securityCode.refresh()
      view.etSecurity.text?.clear()
      view.tvSecurityError.isVisible = false
      updateSubmitState()
    }

    view.btnForgotPassword.setOnClickListener { switchMode(MODE_RESET) }
    view.btnSwitchMode.setOnClickListener {
      switchMode(if (mode == MODE_LOGIN) MODE_REGISTER else MODE_LOGIN)
    }
    view.btnTerms.setOnClickListener { showTerms() }

    view.btnSendCode.setOnClickListener {
      val email = view.etEmail.text?.toString()?.trim().orEmpty()
      if (email.isBlank()) {
        showError("请先输入邮箱")
        return@setOnClickListener
      }
      clearError()
      view.btnSendCode.isEnabled = false
      val purpose = if (mode == MODE_REGISTER) "register" else "reset"
      scope.launch {
        runCatching { AccountRepository.sendCode(email, purpose) }
          .onSuccess {
            toast("验证码已发送，请查收邮件")
            startCooldown()
          }
          .onFailure {
            showError(it.message ?: "验证码发送失败")
            view.btnSendCode.isEnabled = true
          }
      }
    }

    view.btnAccountSubmit.setOnClickListener {
      if (busy) return@setOnClickListener
      val email = view.etEmail.text?.toString()?.trim().orEmpty()
      val password = view.etPassword.text?.toString().orEmpty()
      val code = view.etCode.text?.toString()?.trim().orEmpty()

      when {
        email.isBlank() -> {
          showError("请输入邮箱")
          return@setOnClickListener
        }
        password.length !in 6..64 -> {
          showError("密码长度需在 6~64 位")
          return@setOnClickListener
        }
        mode != MODE_LOGIN && code.length != 6 -> {
          showError("请输入 6 位邮箱验证码")
          return@setOnClickListener
        }
        !securityReady() -> {
          view.tvSecurityError.isVisible = true
          return@setOnClickListener
        }
        !view.checkTerms.isChecked -> {
          showError("请先阅读并同意用户协议和隐私政策")
          return@setOnClickListener
        }
      }

      clearError()
      busy = true
      view.btnSendCode.isEnabled = false
      updateSubmitState()
      scope.launch {
        val result = runCatching {
          when (mode) {
            MODE_LOGIN -> AccountRepository.login(email, password)
            MODE_REGISTER -> AccountRepository.register(email, password, code)
            else -> {
              AccountRepository.resetPassword(email, code, password)
              null
            }
          }
        }
        busy = false
        view.btnSendCode.isEnabled = cooldownJob == null
        updateSubmitState()
        result
          .onSuccess { auth ->
            if (auth == null) {
              toast("密码已重置，请用新密码登录")
              switchMode(MODE_LOGIN)
            } else {
              toast("已登录 ${auth.email}")
              CredentialSync.downloadAll()
              SyncRepository.ensureAttached(context)
              dialog.dismiss()
            }
          }
          .onFailure {
            view.securityCode.refresh()
            view.etSecurity.text?.clear()
            // 清空验证码会触发文本监听并隐藏错误提示，因此必须最后再显示失败原因。
            showError(it.message ?: "操作失败，请稍后再试")
          }
      }
    }

    view.btnAccountClose.setOnClickListener { dialog.dismiss() }
    applyMode()

    current = dialog
    dialog.setOnDismissListener {
      cooldownJob?.cancel()
      if (current === dialog) current = null
    }
    dialog.show()

    val metrics = context.resources.displayMetrics
    val width = minOf(
      (metrics.widthPixels * 0.92f).toInt(),
      (440f * metrics.density).toInt(),
    )
    val height = minOf(
      (metrics.heightPixels * 0.90f).toInt(),
      (650f * metrics.density).toInt(),
    )
    dialog.window?.setLayout(width, height)
  }
}

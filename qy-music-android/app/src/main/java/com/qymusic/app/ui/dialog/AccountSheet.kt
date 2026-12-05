package com.qymusic.app.ui.dialog

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.drake.tooltip.toast
import com.qymusic.app.R
import com.qymusic.app.account.AccountRepository
import com.qymusic.app.account.CredentialSync
import com.qymusic.app.databinding.DialogAccountBinding
import com.qymusic.app.sync.SyncRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * QY 账号登录 / 注册 / 找回密码弹窗（底部弹出）。
 *
 * 注册与找回密码都要先发邮箱验证码；登录只需要邮箱 + 密码。
 */
object AccountSheet {

  private const val MODE_LOGIN = 0
  private const val MODE_REGISTER = 1
  private const val MODE_RESET = 2

  private const val COOLDOWN_SECONDS = 60

  private var current: Dialog? = null

  fun show(host: Fragment) {
    if (current?.isShowing == true) {
      return
    }
    val context = host.requireContext()
    val view = DialogAccountBinding.inflate(host.layoutInflater)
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

    fun applyMode() {
      val needCode = mode != MODE_LOGIN
      view.groupCode.isVisible = needCode
      view.tvAccountTitle.text = when (mode) {
        MODE_LOGIN -> "登录 QY MUSIC"
        MODE_REGISTER -> "注册 QY MUSIC"
        else -> "找回密码"
      }
      view.btnAccountSubmit.text = when (mode) {
        MODE_LOGIN -> "登录"
        MODE_REGISTER -> "注册并登录"
        else -> "重置密码"
      }
      view.tilPassword.hint = if (mode == MODE_RESET) "新密码（6~64 位）" else "密码（6~64 位）"
      view.tvAccountHint.text = when (mode) {
        MODE_LOGIN -> "登录后同一账号的手机 / 电脑自动互联"
        MODE_REGISTER -> "验证码 10 分钟内有效，填写邮箱收到的 6 位数字"
        else -> "验证码会发到你的邮箱，验证通过后即可设置新密码"
      }
      clearError()
    }

    fun setLoading(loading: Boolean) {
      view.btnAccountSubmit.isEnabled = !loading
      view.btnSendCode.isEnabled = !loading && cooldownJob == null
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
        view.btnSendCode.isEnabled = true
        cooldownJob = null
      }
    }

    view.toggleAccountMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
      if (!isChecked) {
        return@addOnButtonCheckedListener
      }
      mode = when (checkedId) {
        R.id.btn_mode_register -> MODE_REGISTER
        R.id.btn_mode_reset -> MODE_RESET
        else -> MODE_LOGIN
      }
      applyMode()
    }
    view.toggleAccountMode.check(R.id.btn_mode_login)
    applyMode()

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
      if (busy) {
        return@setOnClickListener
      }
      val email = view.etEmail.text?.toString()?.trim().orEmpty()
      val password = view.etPassword.text?.toString().orEmpty()
      val code = view.etCode.text?.toString()?.trim().orEmpty()
      if (email.isBlank()) {
        showError("请输入邮箱")
        return@setOnClickListener
      }
      if (password.length < 6 || password.length > 64) {
        showError("密码长度需在 6~64 位")
        return@setOnClickListener
      }
      if (mode != MODE_LOGIN && code.isBlank()) {
        showError("请输入邮箱验证码")
        return@setOnClickListener
      }
      clearError()
      busy = true
      setLoading(true)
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
        setLoading(false)
        result
          .onSuccess { auth ->
            if (auth == null) {
              toast("密码已重置，请用新密码登录")
              view.etPassword.text?.clear()
              view.etCode.text?.clear()
              view.toggleAccountMode.check(R.id.btn_mode_login)
            } else {
              toast("已登录 ${auth.email}")
              CredentialSync.downloadAll()
              SyncRepository.ensureAttached(context)
              dialog.dismiss()
            }
          }
          .onFailure { showError(it.message ?: "操作失败，请稍后再试") }
      }
    }

    view.btnAccountCancel.setOnClickListener { dialog.dismiss() }

    current = dialog
    dialog.setOnDismissListener {
      cooldownJob?.cancel()
      if (current === dialog) {
        current = null
      }
    }
    dialog.show()
  }
}

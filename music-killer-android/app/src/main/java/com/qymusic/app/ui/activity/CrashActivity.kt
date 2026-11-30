package com.qymusic.app.ui.activity

import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import com.drake.engine.base.EngineToolbarActivity
import com.drake.tooltip.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.qymusic.app.QYMusicApplication
import com.qymusic.app.R
import com.qymusic.app.databinding.ActivityCrashBinding
import com.qymusic.app.utils.CrashReporter
import com.qymusic.app.utils.startActivity
import kotlinx.coroutines.launch

/**
 * App全局闪退处理
 */
class CrashActivity: EngineToolbarActivity<ActivityCrashBinding>(R.layout.activity_crash) {

  companion object {

    private const val PARAM_LOG = "log"

    private const val PARAM_ANR = "anr"

    fun actionStart(log: String, isAnr: Boolean = false) {
      startActivity<CrashActivity>(PARAM_LOG to log, PARAM_ANR to isAnr)
    }
  }

  /** 防止重复提交：成功后按钮保持「已反馈」 */
  private var feedbackSent = false

  @OptIn(UnstableApi::class)
  override fun initView() {
    title = "抱歉，系统崩溃了！"

    binding.restartApp.setOnClickListener {
      finish()
    }

    binding.feedback.setOnClickListener {
      sendFeedback()
    }

    if (intent.getBooleanExtra(PARAM_ANR, false)) {
      MaterialAlertDialogBuilder(QYMusicApplication.context)
        .setTitle("提示")
        .setMessage("App长时间没有响应，已触发保护机制，自动闪退。日志已保存至设备！点击重启按钮即可恢复运行！")
        .setPositiveButton("重启App") {dialog, which ->
          finish()
          startActivity<MainActivity>()
        }
        .setNegativeButton("取消", null)
        .show()
    }
  }

  override fun initData() {
    intent?.getStringExtra(PARAM_LOG)?.let { log ->
      binding.tvCrashContent.text = log
    }
    // 没有日志时反馈没有意义，直接隐藏
    val hasLog = intent?.getStringExtra(PARAM_LOG)?.isNotBlank() == true
    binding.feedback.visibility = if (hasLog) android.view.View.VISIBLE else android.view.View.GONE
  }

  /**
   * 把当前崩溃日志发给服务器。
   *
   * 日志本身在启动崩溃页时已随 Intent 带过来；崩溃进程可能已被系统重建，
   * 因此这里只做一次轻量请求，失败后允许重试。
   */
  private fun sendFeedback() {
    if (feedbackSent) {
      return
    }
    val log = intent?.getStringExtra(PARAM_LOG).orEmpty()
    if (log.isBlank()) {
      toast("没有可反馈的日志")
      return
    }
    feedbackSent = true
    binding.feedback.isEnabled = false
    binding.feedback.text = "发送中…"
    lifecycleScope.launch {
      val result = CrashReporter.send(log)
      if (result.isSuccess) {
        binding.feedback.text = "已反馈"
        toast("反馈已提交，感谢！")
      } else {
        feedbackSent = false
        binding.feedback.isEnabled = true
        binding.feedback.text = "反馈"
        toast("反馈失败：${result.exceptionOrNull()?.message ?: "网络异常"}")
      }
    }
  }
}

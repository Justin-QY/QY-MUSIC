package com.qymusic.app.utils

import android.os.Build
import com.drake.net.Post
import com.qymusic.app.BuildConfig
import com.qymusic.app.config.Api
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 崩溃日志反馈。
 *
 * 只上传崩溃堆栈、机型与版本信息，不包含账号 Cookie、播放记录等个人数据。
 * 请求走全局 NetConfig 拦截器，自动携带 Version / Timestamp / Sign，
 * 服务端会校验签名、10 秒时间窗并做 IP 限流，避免被刷接口。
 */
object CrashReporter {

  private const val PATH = "/feedback/crash"

  /** 与服务器上限一致：超长日志截断，避免上传被拒绝 */
  private const val MAX_LOG_LENGTH = 32 * 1024

  suspend fun send(log: String): Result<Unit> = runCatching {
    val content = log.take(MAX_LOG_LENGTH)
    require(content.isNotBlank()) { "没有可反馈的日志" }
    withContext(Dispatchers.IO) {
      Post<String>(Api.BASE_API + PATH) {
        json(
          mapOf(
            "versionName" to BuildConfig.VERSION_NAME,
            "versionCode" to BuildConfig.VERSION_CODE.toString(),
            "sdk" to Build.VERSION.SDK_INT.toString(),
            "system" to "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}",
            "content" to content,
            "clientId" to UUID.randomUUID().toString(),
          )
        )
      }.await()
    }
    Unit
  }
}

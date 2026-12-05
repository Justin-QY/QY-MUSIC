package com.qymusic.app.sync

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 设备同步的长连接。
 *
 * 原来每秒向服务器问一次「有没有新命令」，命令到达出声设备最慢要等 1 秒；
 * 现在服务器一有变化就推过来，控制基本零延迟。连不上时自动退回轮询。
 */
object SyncSocket {

  private const val TAG = "SyncSocket"
  private const val RECONNECT_DELAY_MS = 3000L

  private val json = Json { ignoreUnknownKeys = true }
  private val main = Handler(Looper.getMainLooper())

  private var client: OkHttpClient? = null

  /** 当前这条连接；旧连接的回调一律忽略 */
  @Volatile private var current: WebSocket? = null

  @Volatile
  var connected: Boolean = false
    private set

  /** 已登录并接入同步时保证长连接在，否则断开 */
  fun sync() {
    if (!SPConfig.isAccountLoggedIn() || !SyncRepository.isJoined) {
      stop()
      return
    }
    if (current != null) {
      return
    }
    val account = SPConfig.accountToken()
    val session = SPConfig.syncSessionId()
    val token = SPConfig.syncToken()
    val device = SyncRepository.deviceId
    if (account.isBlank() || session.isBlank() || token.isBlank()) {
      return
    }
    fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
    val url = buildString {
      append(Api.BASE_API.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://"))
      append("/sync/ws?sessionId=").append(enc(session))
      append("&deviceId=").append(enc(device))
      append("&token=").append(enc(token))
    }
    val okHttp = client ?: OkHttpClient.Builder()
      .pingInterval(25, TimeUnit.SECONDS)
      .build()
      .also { client = it }
    val request = Request.Builder()
      .url(url)
      // 账号凭证：服务端用它核对「这个同步会话属于当前登录的账号」
      .header("Authorization", "Bearer $account")
      .build()
    current = okHttp.newWebSocket(request, listener)
    Log.i(TAG, "正在连接长连接")
  }

  fun stop() {
    connected = false
    current?.close(1000, null)
    current = null
  }

  /** 会话或账号变了：断开后用新的会话重连 */
  fun restart() {
    stop()
    sync()
  }

  private val listener = object : WebSocketListener() {
    override fun onOpen(webSocket: WebSocket, response: Response) {
      if (webSocket !== current) {
        return
      }
      connected = true
      Log.i(TAG, "长连接已建立")
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
      if (webSocket !== current) return
      val snapshot = runCatching { json.decodeFromString<SyncSnapshot>(text) }.getOrNull()
      if (snapshot == null) {
        return
      }
      main.post {
        if (webSocket === current) SyncPlayback.onPushed(snapshot)
      }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
      webSocket.close(code, reason)
      main.post {
        if (webSocket !== current) return@post
        if (code == 1008) SyncRepository.clear()
        else disconnected(webSocket, "连接正在关闭 code=$code")
      }
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
      disconnected(webSocket, "连接已关闭 code=$code")
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
      disconnected(webSocket, "连接失败: ${t.message}")
    }
  }

  private fun disconnected(webSocket: WebSocket, reason: String) {
    // 旧连接的回调：不影响当前连接
    if (webSocket !== current) {
      return
    }
    connected = false
    current = null
    Log.i(TAG, reason)
    // 还在同步会话里就过一会儿重连；这期间 SyncPlayback 会自动退回轮询
    main.postDelayed({ sync() }, RECONNECT_DELAY_MS)
  }
}

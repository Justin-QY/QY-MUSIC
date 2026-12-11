package com.qymusic.app.sync

import android.content.Context
import android.os.Build
import com.drake.net.Get
import com.drake.net.Post
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SyncRemoteInfo(
  val track: SyncTrack?, val positionMs: Long, val playing: Boolean,
  val deviceId: String, val deviceName: String,
)

data class SyncConnectionState(val connecting: Boolean = false, val error: String? = null)

/** 双凭证与请求代次隔离，换账号或重连后丢弃旧请求的回包。 */
object SyncRepository {
  private const val PATH = "/sync"
  private val attachMutex = Mutex()
  private val _connection = MutableStateFlow(SyncConnectionState())
  val connection = _connection.asStateFlow()
  private val _snapshot = MutableStateFlow<SyncSnapshot?>(null)
  val snapshot = _snapshot.asStateFlow()
  private val _queue = MutableStateFlow<List<SyncTrack>>(emptyList())
  val queue = _queue.asStateFlow()
  @Volatile private var generation = 0L
  @Volatile var queueVersion = -1L
    private set
  val deviceId: String get() = SPConfig.syncDeviceId()
  val isJoined: Boolean get() = SPConfig.isAccountLoggedIn() && SPConfig.hasSyncSession()
  val isActive: Boolean get() = _snapshot.value?.state?.activeDeviceId == deviceId
  val isRemoteActive: Boolean get() = remoteInfo() != null
  val code: String get() = _snapshot.value?.state?.code.orEmpty()

  private data class Identity(val account: String, val session: String, val token: String, val device: String, val generation: Long)
  private fun identity() = Identity(SPConfig.accountToken(), SPConfig.syncSessionId(), SPConfig.syncToken(), deviceId, generation)
  private fun current(id: Identity) = id == identity() && id.account.isNotBlank()

  fun remoteInfo(snapshot: SyncSnapshot? = _snapshot.value): SyncRemoteInfo? {
    if (snapshot == null || !isJoined) return null
    val state = snapshot.state
    val active = state.activeDeviceId
    if (active.isNullOrBlank() || active == deviceId) return null
    val elapsed = if (state.playing) (snapshot.serverTime - state.updatedAt).coerceAtLeast(0L) else 0L
    val duration = (state.track?.duration ?: 0L) * 1000L
    val position = (state.positionMs + elapsed).coerceAtLeast(0L).let { if (duration > 0L) it.coerceAtMost(duration) else it }
    return SyncRemoteInfo(state.track, position, state.playing,
      active, snapshot.devices.firstOrNull { it.id == active }?.name?.takeIf { it.isNotBlank() } ?: "其他设备")
  }

  fun activeDeviceName(snapshot: SyncSnapshot? = _snapshot.value): String? {
    val active = snapshot?.state?.activeDeviceId ?: return null
    return if (active == deviceId) SPConfig.syncDeviceName().ifBlank { "本机" }
    else snapshot.devices.firstOrNull { it.id == active }?.name
  }

  fun deviceName(context: Context): String {
    normalizeDeviceName(SPConfig.syncDeviceName())?.let { return it }
    val fallback = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android 设备" }
    SPConfig.saveSyncDeviceName(fallback)
    return fallback
  }

  /** 弹窗、页面、播放器并发接入时，只发一次请求，避免令牌互相作废。 */
  suspend fun ensureAttached(context: Context) = attachMutex.withLock {
    if (isJoined || !SPConfig.isAccountLoggedIn()) return@withLock
    val id = identity()
    _connection.value = SyncConnectionState(connecting = true)
    try {
      val result = withContext(Dispatchers.IO) {
        Post<SyncSnapshot>(Api.BASE_API + "$PATH/attach") {
          addHeader("Authorization", "Bearer ${id.account}")
          json(SyncJson.request(SyncRequest(deviceId = id.device, deviceName = deviceName(context), platform = "android")))
        }.await()
      }
      if (!current(id)) return@withLock
      require(result.deviceId == id.device && !result.token.isNullOrBlank() && result.state.sessionId.isNotBlank()) {
        "同步服务返回了无效的会话"
      }
      SPConfig.saveSyncSession(result.state.sessionId, result.token!!)
      queueVersion = -1
      _queue.value = emptyList()
      _snapshot.value = result
      _connection.value = SyncConnectionState()
      SyncSocket.restart()
      SyncPlayback.onPushed(result)
    } catch (error: Exception) {
      if (error is CancellationException) throw error
      if (current(id)) _connection.value = SyncConnectionState(error = error.message ?: "暂时无法连接，请重试")
    } finally {
      if (_connection.value.connecting && current(id)) _connection.value = SyncConnectionState()
    }
  }

  suspend fun reconnect(context: Context) {
    clear()
    ensureAttached(context)
    if (isJoined) poll()
  }

  private suspend fun <T> request(action: suspend (Identity) -> T): T? {
    if (!isJoined) return null
    val id = identity()
    return try {
      val result = action(id)
      if (current(id)) { _connection.value = SyncConnectionState(); result } else null
    } catch (error: Exception) {
      if (error is CancellationException) throw error
      if (current(id)) {
        val message = error.message ?: "同步连接失败，请稍后重试"
        if (message.contains("会话") || message.contains("令牌")) clear()
        _connection.value = SyncConnectionState(error = message)
      }
      null
    }
  }

  suspend fun poll(): SyncSnapshot? = request { id ->
    withContext(Dispatchers.IO) {
      Get<SyncSnapshot>(Api.BASE_API + "$PATH/state") {
        addQuery("sessionId", id.session); addQuery("deviceId", id.device)
        addHeader("X-Sync-Token", id.token); addHeader("Authorization", "Bearer ${id.account}")
      }.await()
    }
  }?.takeIf { accept(it) }

  suspend fun refreshQueue(): SyncQueue? = request { id ->
    withContext(Dispatchers.IO) {
      Get<SyncQueue>(Api.BASE_API + "$PATH/queue") {
        addQuery("sessionId", id.session); addQuery("deviceId", id.device)
        addHeader("X-Sync-Token", id.token); addHeader("Authorization", "Bearer ${id.account}")
      }.await()
    }
  }?.also { queueVersion = it.version; _queue.value = it.queue }

  private suspend fun send(path: String, body: SyncRequest): SyncSnapshot? = request { id ->
    withContext(Dispatchers.IO) {
      Post<SyncSnapshot>(Api.BASE_API + PATH + path) {
        addHeader("X-Sync-Token", id.token); addHeader("Authorization", "Bearer ${id.account}")
        json(SyncJson.request(body.copy(sessionId = id.session, deviceId = id.device)))
      }.await()
    }
  }?.takeIf { accept(it) }

  suspend fun command(type: String, positionMs: Long? = null, index: Int? = null,
    playing: Boolean? = null, targetDeviceId: String? = null, queue: List<SyncTrack>? = null): SyncSnapshot? =
    send("/command", SyncRequest(type = type, positionMs = positionMs, index = index, playing = playing,
      targetDeviceId = targetDeviceId, queue = queue))?.also { SyncPlayback.onPushed(it) }

  suspend fun report(positionMs: Long, playing: Boolean, index: Int, track: SyncTrack?, queue: List<SyncTrack>?, appliedCommandVersion: Long): SyncSnapshot? =
    send("/report", SyncRequest(positionMs = positionMs, playing = playing, index = index, track = track, queue = queue,
      appliedCommandVersion = appliedCommandVersion))

  suspend fun selectOutput(targetDeviceId: String): SyncSnapshot? =
    send("/select", SyncRequest(type = "select", targetDeviceId = targetDeviceId))?.also { SyncPlayback.onPushed(it) }

  suspend fun leave(logout: Boolean = false) {
    val id = identity()
    if (logout) {
      SPConfig.clearAccount()
      com.qymusic.app.account.CredentialSync.clearLocal()
    }
    clear()
    if (id.session.isBlank()) return
    try {
      withContext(Dispatchers.IO) {
        Post<String>(Api.BASE_API + "$PATH/leave") {
          addHeader("X-Sync-Token", id.token); addHeader("Authorization", "Bearer ${id.account}")
          json(SyncJson.request(SyncRequest(sessionId = id.session, deviceId = id.device)))
        }.await()
      }
    } catch (error: Exception) { if (error is CancellationException) throw error }
  }

  fun clear() {
    generation++
    SPConfig.clearSyncSession()
    _snapshot.value = null
    _queue.value = emptyList()
    queueVersion = -1
    _connection.value = SyncConnectionState()
    SyncSocket.stop()
    SyncPlayback.resetSession()
  }

  @Synchronized fun accept(snapshot: SyncSnapshot?): Boolean {
    if (snapshot == null || !isJoined || snapshot.state.sessionId != SPConfig.syncSessionId()) return false
    val previous = _snapshot.value
    if (previous != null && (snapshot.state.version < previous.state.version ||
        snapshot.state.version == previous.state.version && snapshot.serverTime < previous.serverTime)) return false
    _snapshot.value = snapshot
    return true
  }
}

package com.qymusic.app.sync

import android.content.Context
import android.os.Build
import com.drake.net.Get
import com.drake.net.Post
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * 别的设备在出声时的播放信息。
 *
 * 位置已经按「服务端时间 - 状态更新时间」补偿过，界面直接用即可。
 */
data class SyncRemoteInfo(
  val track: SyncTrack?,
  val positionMs: Long,
  val playing: Boolean,
  val deviceId: String,
  val deviceName: String,
)

/**
 * 跨设备同步的 HTTP 层。
 *
 * MVP 用轮询：客户端每秒拉一次 [poll]，出声设备每 2 秒 [report] 一次真实进度。
 * 会话 token 存在 SPConfig 里，创建/加入后就不再需要账号体系。
 *
 * 注意：drake Net 的 Get/Post 是 CoroutineScope 的扩展函数，所以请求都放在
 * withContext(Dispatchers.IO) 里执行。
 */
object SyncRepository {

  private const val PATH = "/sync"

  private val _snapshot = MutableStateFlow<SyncSnapshot?>(null)
  val snapshot: StateFlow<SyncSnapshot?> = _snapshot.asStateFlow()

  private val _queue = MutableStateFlow<List<SyncTrack>>(emptyList())
  val queue: StateFlow<List<SyncTrack>> = _queue.asStateFlow()

  /** 已拉取到的队列版本，用来判断是否需要重新拉整份歌单 */
  @Volatile
  var queueVersion: Long = -1L
    private set

  val deviceId: String get() = SPConfig.syncDeviceId()

  val isJoined: Boolean get() = SPConfig.hasSyncSession()

  val isActive: Boolean get() = _snapshot.value?.state?.activeDeviceId == deviceId

  /**
   * 别的设备在出声时的播放信息；本机出声或还没接入同步时返回 null。
   *
   * 界面（底栏 / 播放页）靠它判断现在该显示谁的歌、按钮该发给谁。
   */
  fun remoteInfo(snapshot: SyncSnapshot? = _snapshot.value): SyncRemoteInfo? {
    if (snapshot == null || !isJoined) {
      return null
    }
    val state = snapshot.state
    val active = state.activeDeviceId
    if (active.isNullOrBlank() || active == deviceId) {
      return null
    }
    val elapsed =
      if (state.playing) (snapshot.serverTime - state.updatedAt).coerceAtLeast(0L) else 0L
    val device = snapshot.devices.firstOrNull { it.id == active }
    return SyncRemoteInfo(
      track = state.track,
      positionMs = (state.positionMs + elapsed).coerceAtLeast(0L),
      playing = state.playing,
      deviceId = active,
      deviceName = device?.name?.takeIf { it.isNotBlank() } ?: "其他设备",
    )
  }

  /** 当前是否有别的设备在出声 */
  val isRemoteActive: Boolean get() = remoteInfo() != null

  /** 当前出声设备的名字；本机出声时返回本机名 */
  fun activeDeviceName(snapshot: SyncSnapshot? = _snapshot.value): String? {
    val active = snapshot?.state?.activeDeviceId ?: return null
    if (active == deviceId) {
      return deviceName()
    }
    return snapshot.devices.firstOrNull { it.id == active }?.name?.takeIf { it.isNotBlank() }
  }

  private fun deviceName(): String = SPConfig.syncDeviceName().ifBlank { "本机" }

  val code: String get() = _snapshot.value?.state?.code.orEmpty()

  fun deviceName(context: Context): String {
    val saved = SPConfig.syncDeviceName()
    if (saved.isNotBlank()) return saved
    val name = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    SPConfig.saveSyncDeviceName(name)
    return name
  }

  // ------------------------------------------------------------------ 会话

  /** 账号登录后接入同步会话：同一账号的设备自动进入同一个会话，不需要配对码 */
  suspend fun attach(context: Context): SyncSnapshot = withContext(Dispatchers.IO) {
    Post<SyncSnapshot>(Api.BASE_API + "$PATH/attach") {
      addHeader("Authorization", "Bearer " + SPConfig.accountToken())
      json(
        "deviceId" to deviceId,
        "deviceName" to deviceName(context),
        "platform" to "android",
      )
    }.await()
  }.also { save(it) }

  /** 已登录但还没有会话时自动接入；失败不抛异常，下一轮再试 */
  suspend fun ensureAttached(context: Context) {
    if (isJoined || !SPConfig.isAccountLoggedIn()) {
      return
    }
    runCatching { attach(context) }
  }

  suspend fun poll(): SyncSnapshot? {
    if (!isJoined) return null
    return runCatching {
      withContext(Dispatchers.IO) {
        Get<SyncSnapshot>(Api.BASE_API + "$PATH/state") {
          addQuery("sessionId", SPConfig.syncSessionId())
          addQuery("deviceId", deviceId)
          addHeader("X-Sync-Token", SPConfig.syncToken())
        }.await()
      }
    }.onSuccess { _snapshot.value = it }
      .onFailure { error ->
        // 会话过期 / 令牌失效时直接退出，避免每秒都报错
        val message = error.message.orEmpty()
        if (message.contains("会话") || message.contains("令牌")) {
          clear()
        }
      }
      .getOrNull()
  }

  suspend fun refreshQueue(): SyncQueue? {
    if (!isJoined) return null
    return runCatching {
      withContext(Dispatchers.IO) {
        Get<SyncQueue>(Api.BASE_API + "$PATH/queue") {
          addQuery("sessionId", SPConfig.syncSessionId())
          addQuery("deviceId", deviceId)
          addHeader("X-Sync-Token", SPConfig.syncToken())
        }.await()
      }
    }.onSuccess {
      queueVersion = it.version
      _queue.value = it.queue
    }.getOrNull()
  }

  // ------------------------------------------------------------------ 指令

  suspend fun command(
    type: String,
    positionMs: Long? = null,
    index: Int? = null,
    playing: Boolean? = null,
    targetDeviceId: String? = null,
    queue: List<SyncTrack>? = null,
  ): SyncSnapshot? {
    if (!isJoined) return null
    return runCatching {
      withContext(Dispatchers.IO) {
        Post<SyncSnapshot>(Api.BASE_API + "$PATH/command") {
          addHeader("X-Sync-Token", SPConfig.syncToken())
          json(
            "sessionId" to SPConfig.syncSessionId(),
            "deviceId" to deviceId,
            "type" to type,
            "positionMs" to positionMs,
            "index" to index,
            "playing" to playing,
            "targetDeviceId" to targetDeviceId,
            "queue" to queue,
          )
        }.await()
      }
    }.onSuccess { _snapshot.value = it }.getOrNull()
  }

  suspend fun report(
    positionMs: Long,
    playing: Boolean,
    index: Int,
    track: SyncTrack?,
    queue: List<SyncTrack>?,
  ): SyncSnapshot? {
    if (!isJoined) return null
    return runCatching {
      withContext(Dispatchers.IO) {
        Post<SyncSnapshot>(Api.BASE_API + "$PATH/report") {
          addHeader("X-Sync-Token", SPConfig.syncToken())
          json(
            "sessionId" to SPConfig.syncSessionId(),
            "deviceId" to deviceId,
            "positionMs" to positionMs,
            "playing" to playing,
            "index" to index,
            "track" to track,
            "queue" to queue,
          )
        }.await()
      }
    }.onSuccess { _snapshot.value = it }.getOrNull()
  }

  suspend fun selectOutput(targetDeviceId: String): SyncSnapshot? {
    if (!isJoined) return null
    return runCatching {
      withContext(Dispatchers.IO) {
        Post<SyncSnapshot>(Api.BASE_API + "$PATH/select") {
          addHeader("X-Sync-Token", SPConfig.syncToken())
          json(
            "sessionId" to SPConfig.syncSessionId(),
            "deviceId" to deviceId,
            "type" to "select",
            "targetDeviceId" to targetDeviceId,
          )
        }.await()
      }
    }.onSuccess { _snapshot.value = it }.getOrNull()
  }

  suspend fun leave() {
    if (!isJoined) return
    runCatching {
      withContext(Dispatchers.IO) {
        Post<String>(Api.BASE_API + "$PATH/leave") {
          addHeader("X-Sync-Token", SPConfig.syncToken())
          json(
            "sessionId" to SPConfig.syncSessionId(),
            "deviceId" to deviceId,
          )
        }.await()
      }
    }
    clear()
  }

  // ------------------------------------------------------------------ 内部

  private fun save(snapshot: SyncSnapshot) {
    val token = snapshot.token
    val id = snapshot.deviceId
    if (!token.isNullOrBlank() && !id.isNullOrBlank()) {
      SPConfig.saveSyncSession(snapshot.state.sessionId, token)
    }
    _snapshot.value = snapshot
    queueVersion = -1L
    _queue.value = emptyList()
  }

  fun clear() {
    SPConfig.clearSyncSession()
    _snapshot.value = null
    _queue.value = emptyList()
    queueVersion = -1L
  }
}

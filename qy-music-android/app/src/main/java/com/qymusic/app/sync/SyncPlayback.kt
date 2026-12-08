package com.qymusic.app.sync

import android.content.Context
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.qymusic.app.config.SPConfig
import com.qymusic.app.utils.getMusicInfo
import com.qymusic.app.utils.toMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

/**
 * 播放器侧的同步桥：每秒拉一次会话状态，出声设备负责把远程命令落到 ExoPlayer，
 * 并每 2 秒上报一次真实进度。
 *
 * 约定：
 * - 只有 activeDeviceId 对应的设备真正出声，其余设备保持暂停；
 * - 播放控制作用于选定的出声设备，只有设备选择操作才转移出声权；
 * - 命令统一由服务端下发，本机不重复执行，避免 next/prev 被跳两次。
 */
object SyncPlayback {

  private const val TAG = "SyncPlayback"

  private var player: ExoPlayer? = null
  private var scope: CoroutineScope? = null
  private var appContext: Context? = null

  private var lastCommandVersion = -1L
  private var lastQueueVersion = -1L
  private var lastReportedQueueSize = -1
  private var reportTick = 0
  private var lastActive = false
  private var lastReportedIndex = -1
  private var lastReportedPlaying = false

  /** 队列内容变过，下次上报要带上整份队列 */
  private var queueDirty = false

  /** 本机点了播放、正在接管出声 */
  private var takeoverPending = false

  /** 上报串行执行：切歌时的即时上报和定时上报不能同时发出，否则响应顺序可能颠倒 */
  private val reportMutex = kotlinx.coroutines.sync.Mutex()

  /** 应用远程状态串行执行：轮询结果和长连接推送不能同时改播放器 */
  private val applyMutex = kotlinx.coroutines.sync.Mutex()

  private var pollTick = 0
  private var applyingRemote = false

  fun resetSession() {
    lastCommandVersion = -1L
    lastQueueVersion = -1L
    lastReportedQueueSize = -1
    lastActive = false
    takeoverPending = false
    queueDirty = true
    pollTick = 0
  }

  @JvmStatic
  fun attach(context: Context, exoPlayer: ExoPlayer) {
    detach()
    player = exoPlayer
    appContext = context.applicationContext
    exoPlayer.removeListener(playbackListener)
    exoPlayer.addListener(playbackListener)
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { job ->
      job.launch { loop() }
    }
  }

  @JvmStatic
  fun detach() {
    player?.removeListener(playbackListener)
    scope?.cancel()
    scope = null
    player = null
    appContext = null
    lastCommandVersion = -1L
    lastQueueVersion = -1L
    lastReportedQueueSize = -1
    reportTick = 0
    lastActive = false
  }

  /**
   * 本机切歌、播放 / 暂停的瞬间就上报一次。
   *
   * 原来只靠每 2 秒一次的定时上报，另一台设备按「下一首」时服务端可能还是旧索引，
   * 结果是重播当前这首而不是切到下一首。
   */
  private val playbackListener = object : Player.Listener {
    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
      scope?.launch { reportIfActive(force = true) }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
      scope?.launch { reportIfActive(force = true) }
    }

    override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
      // 换了歌单 / 加减歌曲：队列内容变了（首数可能一样），下次上报带上整份队列
      queueDirty = true
      scope?.launch { reportIfActive(force = true) }
    }
  }

  private suspend fun loop() {
    while (currentCoroutineContext().isActive) {
      // 没登录 / 没会话时它会自己断开；有会话时保证长连接在
      SyncSocket.sync()
      if (SPConfig.isAccountLoggedIn()) {
        if (!SyncRepository.isJoined) {
          // 已登录账号但还没会话：自动接入，失败下一轮再试
          appContext?.let { SyncRepository.ensureAttached(it) }
        } else {
          runCatching { tick() }
        }
      }
      delay(1000)
    }
  }

  /** 长连接推来了最新状态：立刻应用，不再等下一次轮询 */
  fun onPushed(snapshot: SyncSnapshot) {
    if (!SyncRepository.accept(snapshot)) return
    scope?.launch {
      applyMutex.withLock {
        if (isStale(snapshot) || !SyncRepository.accept(snapshot)) {
          return@withLock
        }
        SyncRepository.accept(snapshot)
        applyRemote(snapshot)
      }
    }
  }

  /** 同一会话里版本号更小的状态是过期的（长连接推送和轮询结果可能乱序到达） */
  private fun isStale(snapshot: SyncSnapshot): Boolean {
    val current = SyncRepository.snapshot.value ?: return false
    return current.state.sessionId == snapshot.state.sessionId &&
      snapshot.state.version < current.state.version
  }

  private suspend fun tick() {
    val known = SyncRepository.snapshot.value
    // 只有一台设备在线时没必要每秒问服务器：长连接在就完全靠推送，
    // 长连接不在才轮询（有其他设备在线时每秒，否则每 10 秒）
    val othersOnline = known != null && known.devices.any {
      it.id != SyncRepository.deviceId && System.currentTimeMillis() - it.lastSeen < 15_000L
    }
    pollTick++
    val needPoll = pollTick % 10 == 0 || (!SyncSocket.connected && (othersOnline || known == null))
    if (needPoll) {
      val fresh = SyncRepository.poll() ?: return
      applyMutex.withLock { if (!isStale(fresh)) applyRemote(fresh) }
    }
    SyncRepository.snapshot.value?.let { snapshot ->
      applyMutex.withLock { if (!isStale(snapshot)) applyRemote(snapshot) }
    }
    reportIfActive()
  }

  // ------------------------------------------------------------------ 应用远程状态

  private suspend fun applyRemote(snapshot: SyncSnapshot) {
    if (snapshot.state.sessionId != SPConfig.syncSessionId()) return
    val p = player ?: return
    val state = snapshot.state
    val self = SyncRepository.deviceId

    if (state.activeDeviceId != self) {
      if (lastCommandVersion < 0 && state.queueSize == 0 && p.playWhenReady && p.mediaItemCount > 0) {
        takeoverPending = true
        SyncRepository.selectOutput(self)
        return
      }
      if (lastActive) {
        // 刚被切走：立即静音，不要又抢回出声权
        if (p.playWhenReady) {
          Log.i(TAG, "出声权被切走，本机暂停")
          p.pause()
        }
      } else if (p.playWhenReady) {
        Log.i(TAG, "本机不是出声设备且队列为空，暂停")
        p.pause()
      }
      lastActive = false
      lastCommandVersion = state.commandVersion
      return
    }

    val becameActive = !lastActive
    lastActive = true
    // 新会话没有共享队列时，保留本机正在播放的歌曲并立即上报。
    if (becameActive && state.queueSize == 0 && p.mediaItemCount > 0) {
      lastCommandVersion = state.commandVersion
      queueDirty = true
      reportIfActive(force = true)
      return
    }
    if (state.commandVersion == lastCommandVersion && !becameActive) {
      return
    }

    if (takeoverPending) {
      // 刚接管出声：以本机正在播的为准，不能被上一台设备的歌和进度拉回去
      takeoverPending = false
      lastCommandVersion = state.commandVersion
      queueDirty = true
      lastReportedQueueSize = -1
      reportIfActive(force = true)
      return
    }
    Log.i(
      TAG,
      "应用远程命令: cmd=${state.commandVersion} index=${state.index}/${p.mediaItemCount} " +
        "本机index=${p.currentMediaItemIndex} playing=${state.playing} " +
        "pos=${state.positionMs} becameActive=$becameActive " +
        "本机state=${p.playbackState} playWhenReady=${p.playWhenReady}"
    )

    val expected = state.positionMs +
      if (state.playing) (snapshot.serverTime - state.updatedAt).coerceAtLeast(0L) else 0L
    val suppressInitialAutoplay = lastCommandVersion < 0L

    applyingRemote = true
    try {
    if (becameActive || state.queueVersion != lastQueueVersion) {
      // 接管输出或收到更换队列命令时采用共享队列；自身上报已确认的版本不会重建。
      val queue = SyncRepository.refreshQueue()
      if (snapshot.state.sessionId != SPConfig.syncSessionId() ||
          SyncRepository.snapshot.value?.state?.commandVersion != state.commandVersion) return
      if (queue == null) return
      Log.i(TAG, "成为出声设备，采用对方队列: ${queue?.queue?.size ?: -1} 首，定位到 index=${state.index}")
      if (queue.queue.isEmpty()) {
        p.clearMediaItems()
        p.pause()
        lastQueueVersion = queue.version
      } else {
        lastQueueVersion = queue.version
        val items = queue.queue.map { it.toMusicModel().toMediaItem(SPConfig.currentBridge()) }
        val index = state.index.coerceIn(0, items.lastIndex)
        p.setMediaItems(items, index, expected)
        p.prepare()
        lastReportedQueueSize = items.size
        queueDirty = true
      }
    } else if (state.index != p.currentMediaItemIndex) {
      val index = state.index.coerceIn(0, (p.mediaItemCount - 1).coerceAtLeast(0))
      Log.i(TAG, "切到 index=$index，位置 $expected ms")
      p.seekTo(index, expected)
    } else if (abs(p.currentPosition - expected) > 1500L) {
      // 只有明显偏离才 seek，避免播放/暂停命令把声音拉回去
      Log.i(TAG, "进度对齐: 本机 ${p.currentPosition} -> $expected")
      p.seekTo(expected)
    }

    if (state.playing && suppressInitialAutoplay) {
      // 冷启动只恢复队列和进度，不续播上次的“正在播放”状态。
      // 后续真正由其他设备下发的播放命令仍会正常执行。
      if (p.playWhenReady) p.pause()
      Log.i(TAG, "冷启动恢复为暂停，忽略历史播放状态")
    } else if (state.playing) {
      if (p.playbackState == Player.STATE_IDLE) {
        Log.i(TAG, "播放器处于 IDLE，先 prepare")
        p.prepare()
      }
      Log.i(TAG, "开始播放")
      p.play()
    } else if (p.playWhenReady) {
      Log.i(TAG, "远程要求暂停")
      p.pause()
    }
    lastCommandVersion = state.commandVersion
    } finally {
      applyingRemote = false
    }
    reportIfActive(force = true)
  }

  // ------------------------------------------------------------------ 上报

  private suspend fun reportIfActive(force: Boolean = false) = reportMutex.withLock { doReport(force) }

  private suspend fun doReport(force: Boolean) {
    if (applyingRemote) return
    val p = player ?: return
    val snapshot = SyncRepository.snapshot.value ?: return
    if (snapshot.state.activeDeviceId != SyncRepository.deviceId) {
      return
    }
    reportTick++
    if (!force && reportTick % 2 != 0) {
      return
    }

    val count = p.mediaItemCount
    val track = p.currentMediaItem?.mediaMetadata?.getMusicInfo()?.let { SyncTrack.from(it) }
    val queue = if (queueDirty || count != lastReportedQueueSize) currentQueue(p) else null

    val appliedVersion = lastCommandVersion
    val result = SyncRepository.report(
      positionMs = p.currentPosition,
      playing = p.playWhenReady,
      index = p.currentMediaItemIndex.coerceAtLeast(0),
      track = track,
      queue = queue,
      appliedCommandVersion = appliedVersion,
    ) ?: return

    if (result.state.commandVersion != appliedVersion) {
      onPushed(result)
      return
    }

    if (lastReportedIndex != result.state.index || lastReportedPlaying != result.state.playing) {
      Log.i(
        TAG,
        "已上报: index=${result.state.index} playing=${result.state.playing} " +
          "曲名=${track?.name}"
      )
      lastReportedIndex = result.state.index
      lastReportedPlaying = result.state.playing
    }

    if (queue != null) {
      lastReportedQueueSize = count
      queueDirty = false
    }
    // 本机就是队列的权威来源，上报后以服务端返回的版本为准，避免下一轮又去拉队列
    lastQueueVersion = result.state.queueVersion
  }

  private fun currentQueue(p: ExoPlayer): List<SyncTrack> {
    val list = ArrayList<SyncTrack>(p.mediaItemCount)
    for (i in 0 until p.mediaItemCount) {
      val model = p.getMediaItemAt(i).mediaMetadata.getMusicInfo() ?: continue
      list.add(SyncTrack.from(model))
    }
    return list
  }
}

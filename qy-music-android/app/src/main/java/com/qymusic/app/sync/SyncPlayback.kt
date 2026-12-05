package com.qymusic.app.sync

import android.content.Context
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
import kotlin.math.abs

/**
 * 播放器侧的同步桥：每秒拉一次会话状态，出声设备负责把远程命令落到 ExoPlayer，
 * 并每 2 秒上报一次真实进度。
 *
 * 约定：
 * - 只有 activeDeviceId 对应的设备真正出声，其余设备保持暂停；
 * - 在非出声设备上点播放，会自动把出声设备切到自己；
 * - 命令统一由服务端下发，本机不重复执行，避免 next/prev 被跳两次。
 */
object SyncPlayback {

  private var player: ExoPlayer? = null
  private var scope: CoroutineScope? = null
  private var appContext: Context? = null

  private var lastCommandVersion = -1L
  private var lastQueueVersion = -1L
  private var lastReportedQueueSize = -1
  private var reportTick = 0
  private var lastActive = false

  @JvmStatic
  fun attach(context: Context, exoPlayer: ExoPlayer) {
    detach()
    player = exoPlayer
    appContext = context.applicationContext
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { job ->
      job.launch { loop() }
    }
  }

  @JvmStatic
  fun detach() {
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

  private suspend fun loop() {
    while (currentCoroutineContext().isActive) {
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

  private suspend fun tick() {
    val snapshot = SyncRepository.poll() ?: return
    applyRemote(snapshot)
    reportIfActive()
  }

  // ------------------------------------------------------------------ 应用远程状态

  private suspend fun applyRemote(snapshot: SyncSnapshot) {
    val p = player ?: return
    val state = snapshot.state
    val self = SyncRepository.deviceId

    if (state.activeDeviceId != self) {
      if (lastActive) {
        // 刚被切走：立即静音，不要又抢回出声权
        if (p.playWhenReady) {
          p.pause()
        }
      } else if (p.playWhenReady && p.mediaItemCount > 0) {
        // 本机不是出声设备，但用户在本机点了播放：把出声设备切到本机
        SyncRepository.selectOutput(self)
        return
      } else if (p.playWhenReady) {
        p.pause()
      }
      lastActive = false
      lastCommandVersion = state.commandVersion
      return
    }

    lastActive = true
    if (state.commandVersion == lastCommandVersion) {
      return
    }
    lastCommandVersion = state.commandVersion

    val expected = state.positionMs +
      if (state.playing) (snapshot.serverTime - state.updatedAt).coerceAtLeast(0L) else 0L

    // 队列变了（通常是换了出声设备）才重建本地队列
    if (state.queueVersion != lastQueueVersion) {
      val queue = SyncRepository.refreshQueue()
      if (queue != null && queue.queue.isNotEmpty()) {
        lastQueueVersion = queue.version
        val items = queue.queue.map { it.toMusicModel().toMediaItem(SPConfig.currentBridge()) }
        val index = state.index.coerceIn(0, items.lastIndex)
        p.setMediaItems(items, index, expected)
        p.prepare()
        lastReportedQueueSize = items.size
      }
    } else if (state.index != p.currentMediaItemIndex) {
      val index = state.index.coerceIn(0, (p.mediaItemCount - 1).coerceAtLeast(0))
      p.seekTo(index, expected)
    } else if (abs(p.currentPosition - expected) > 1500L) {
      // 只有明显偏离才 seek，避免播放/暂停命令把声音拉回去
      p.seekTo(expected)
    }

    if (state.playing) {
      if (p.playbackState == Player.STATE_IDLE) {
        p.prepare()
      }
      p.play()
    } else if (p.playWhenReady) {
      p.pause()
    }
  }

  // ------------------------------------------------------------------ 上报

  private suspend fun reportIfActive() {
    val p = player ?: return
    val snapshot = SyncRepository.snapshot.value ?: return
    if (snapshot.state.activeDeviceId != SyncRepository.deviceId) {
      return
    }
    reportTick++
    if (reportTick % 2 != 0) {
      return
    }

    val count = p.mediaItemCount
    val track = p.currentMediaItem?.mediaMetadata?.getMusicInfo()?.let { SyncTrack.from(it) }
    val queue = if (count != lastReportedQueueSize) currentQueue(p) else null

    val result = SyncRepository.report(
      positionMs = p.currentPosition,
      playing = p.playWhenReady,
      index = p.currentMediaItemIndex.coerceAtLeast(0),
      track = track,
      queue = queue,
    ) ?: return

    if (queue != null) {
      lastReportedQueueSize = count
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

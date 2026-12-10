package com.qymusic.app.ui.fragment.play

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.SeekBar
import android.content.Intent
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.drake.net.Get
import com.drake.net.utils.scope
import com.drake.net.utils.scopeDialog
import com.drake.tooltip.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import com.qymusic.app.R
import com.qymusic.app.base.BaseMusicNavFragment
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentMusicPlayBinding
import com.qymusic.app.enums.MusicBridge
import com.qymusic.app.model.ArtistModel
import com.qymusic.app.model.MusicModel
import com.qymusic.app.model.MvInfoModel
import com.qymusic.app.sync.SyncRemoteInfo
import com.qymusic.app.sync.SyncRepository
import com.qymusic.app.sync.SyncSnapshot
import com.qymusic.app.sync.SyncUi
import com.qymusic.app.ui.activity.MvPlayerActivity
import com.qymusic.app.ui.fragment.HomeFragmentDirections
import com.qymusic.app.utils.SpUtils.getRequired
import com.qymusic.app.utils.SpUtils.put
import com.qymusic.app.utils.getMusicInfo
import com.qymusic.app.utils.startPlayback

/**
 * 播放音乐页面
 */
class MusicPlayFragment :
  BaseMusicNavFragment<FragmentMusicPlayBinding>(R.layout.fragment_music_play),
  Player.Listener {

  companion object {

    private const val TAG = "MusicPlayFragment"

    /**
     * 播放状态 TAG
     */
    private const val TAG_PLAY = 1

    /**
     * 暂停状态 TAG
     */
    private const val TAG_PAUSE = 2

    /**
     * 缓冲 / 准备中 TAG
     */
    private const val TAG_LOADING = 3

    /**
     * 进度更新间隔
     */
    private const val PROGRESS_UPDATE_INTERVAL = 200L
  }

  private val handle = Handler(Looper.getMainLooper())

  /**
   * 进度是否正在运行
   */
  private var isRunningProgress = false

  private var isUserTrackProgress = false

  /** 别的设备在出声时的播放信息；本机出声时为 null */
  private var remoteInfo: SyncRemoteInfo? = null

  /** 防止连续点击重复请求 MV。 */
  private var mvRequesting = false

  /**
   * 音乐信息
   */
  private val musicInfo get() = binding.m!!

  /**
   * 用于进度更新
   */
  private val progressRunnable = object : Runnable {
    override fun run() {
      if (view == null || _mediaController == null) { isRunningProgress = false; return }
      if (!isRunningProgress) {
        // 已停止进度
        return
      }
      if (remoteInfo != null) {
        // 远端在出声：进度由同步状态驱动，不读本机播放器
        isRunningProgress = false
        return
      }
      if (isUserTrackProgress) {
        // 用户正在拖动，不要用播放器的位置覆盖滑块，否则手指会被拽回去
        handle.postDelayed(this, PROGRESS_UPDATE_INTERVAL)
        return
      }
      val currentPosition = mediaController.currentPosition
      // 更新进度
      musicInfo.currentPosition = currentPosition
      mainViewModel.updateCurrentPosition(currentPosition)

      // 保险：部分机型在 STATE_READY 回调时 duration 还没同步过来，
      // 会导致进度条 max 为非法值、拖动无效，这里补一次。
      val duration = mediaController.duration
      if (duration > 0 && binding.musicSeekbar.max != duration.toInt()) {
        binding.musicSeekbar.max = duration.toInt()
      }

      if (mediaController.isPlaying) {
        // 循环调用更新进度
        handle.postDelayed(this, PROGRESS_UPDATE_INTERVAL)
      } else {
        isRunningProgress = false
      }
    }
  }

  override fun openMediaController() = true

  override fun onCreateMediaController(controller: MediaController) {
    if (view == null) return
    controller.removeListener(this)
    controller.addListener(this)

    // 界面重建（例如切换曲库后 Activity 重建）时，播放器里可能已经有歌曲，
    // 这里主动同步一次，保证底部播放栏能正确显示当前歌曲而不是空白。
    controller.currentMediaItem?.mediaMetadata?.getMusicInfo()?.let { current ->
      if (current.id != 0L) {
        viewLifecycleOwner.lifecycleScope.launch {
          mainViewModel.updateMusicModel(current)
        }
      }
    }
    // 同步播放状态 / 循环模式 / 进度：从后台回来或 Activity 重建后，
    // 底部播放控件不该因为 ViewModel 状态丢失而消失或显示成暂停。
    mainViewModel.updateIsPlaying(controller.isPlaying)
    mainViewModel.updateIsLoading(controller.playbackState == Player.STATE_BUFFERING)
    mainViewModel.updateRepeatMode(controller.repeatMode)
    mainViewModel.updateCurrentPosition(controller.currentPosition)

    viewLifecycleOwner.lifecycleScope.launch {
      // 播放循环模式修改
      mainViewModel.repeatMode.collect {
        if (it != mediaController.repeatMode) {
          mediaController.repeatMode = it
        }
      }
    }

    // 注意：这里原来还有「isPlaying / currentPosition 变了就去反向操作播放器」的收集器。
    // 播放状态只能单向从播放器流向界面（onIsPlayingChanged → updateIsPlaying）；
    // 反过来会在切歌瞬间（播放器进入缓冲、isPlaying=false）误判成「要播放/要暂停」，
    // 向播放器再发一条暂停命令，表现为切歌后停在暂停、必须手点播放。已彻底移除。
  }

  override fun initData() {
    // 跟随 View 生命周期：视图重建后不会叠加第二个收集器
    viewLifecycleOwner.lifecycleScope.launch {
      // 监听歌曲信息
      mainViewModel.musicModel.collect { musicInfo ->
        if (remoteInfo == null) {
          binding.m = musicInfo
          updateMvButtonVisibility(musicInfo)
        }
      }
    }
    // 跨设备同步：别的设备在出声时，播放页显示那台设备的歌并变成遥控器
    viewLifecycleOwner.lifecycleScope.launch {
      SyncRepository.snapshot.collect { snapshot ->
        applySyncSnapshot(snapshot)
      }
    }
  }

  override fun initView() {
    // 优先为歌名、进度和播放按钮预留空间，封面随可用高度缩放，兼容小屏与大字体。
    binding.root.addOnLayoutChangeListener { view, _, top, _, bottom, _, _, _, _ ->
      val density = resources.displayMetrics.density
      val fontScale = resources.configuration.fontScale
      val reserved = (290f + 90f * (fontScale - 1f).coerceAtLeast(0f)) * density
      val size = minOf(360f * density, view.width - 48f * density,
        (bottom - top - reserved).coerceAtLeast(64f * density)).toInt()
      if (binding.musicCover.layoutParams.height != size) {
        binding.musicCover.layoutParams = binding.musicCover.layoutParams.apply {
          width = size
          height = size
        }
      }
    }
    binding.vm = mainViewModel
    binding.lifecycleOwner = viewLifecycleOwner

    binding.musicArtist.setOnClickListener {
      if (musicModel.artistId == 0L) return@setOnClickListener
      scopeDialog {
        val artistInfo = Get<ArtistModel>(Api.catalog(Api.ARTIST_INFO)) {
          addQuery("artistId", musicInfo.artistId)
        }.await()
        mainViewModel.changeBottomBarExpand(false)
        navController.navigate(HomeFragmentDirections.actionArtistInfo(artistInfo))
      }
    }

    // 更新播放进度
    binding.musicSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        // 进度更新
        if (fromUser) {
          // 如果是用户自己拖动的
          musicInfo.currentPosition = progress.toLong()
        }
      }

      override fun onStartTrackingTouch(seekBar: SeekBar?) {
        // 用户开始拖动时
        isUserTrackProgress = true
        isRunningProgress = false
        Log.i(TAG, "onStartTrackingTouch")
      }

      override fun onStopTrackingTouch(seekBar: SeekBar?) {
        Log.i(TAG, "onStopTrackingTouch")
        isUserTrackProgress = false
        // 用户结束拖动时
        val target = seekBar?.progress?.toLong() ?: 0L
        if (remoteInfo != null) {
          // 远端在出声：把进度发给服务端，由出声设备去 seek
          sendSyncCommand("seek", target)
          return
        }
        mediaController.seekTo(target)
        // 拖动打断了进度轮询，这里恢复，否则拖完之后进度条不再前进
        if (mediaController.isPlaying) {
          runProgress()
        }
      }
    })

    binding.syncChip.setOnClickListener {
      SyncUi.showDevicePicker(requireContext())
    }

    binding.btnMv.setOnClickListener {
      openMv()
    }

    binding.btnPlay.setOnClickListener {
      val remote = remoteInfo
      if (remote != null) {
        sendSyncCommand(if (remote.playing) "pause" else "play")
      } else {
        handlePlayOrPause(it)
      }
    }

    binding.btnPrev.setOnClickListener {
      if (remoteInfo != null) {
        sendSyncCommand("prev")
        return@setOnClickListener
      }
      // 上一首
      if (mediaController.mediaItemCount == 1 && mediaController.repeatMode == Player.REPEAT_MODE_ALL) {
        mediaController.seekToDefaultPosition()
        return@setOnClickListener
      }
      if (mediaController.hasPreviousMediaItem()) {
        mediaController.seekToPreviousMediaItem()
      } else {
        toast("没有上一首了")
      }
    }

    binding.btnNext.setOnClickListener {
      if (remoteInfo != null) {
        sendSyncCommand("next")
        return@setOnClickListener
      }
      // 下一首
      if (mediaController.mediaItemCount == 1 && mediaController.repeatMode == Player.REPEAT_MODE_ALL) {
        mediaController.seekToDefaultPosition()
        return@setOnClickListener
      }
      if (mediaController.hasNextMediaItem()) {
        mediaController.seekToNextMediaItem()
      } else {
        toast("没有下一首了")
      }
    }

    binding.btnMode.setOnClickListener {
      // 修改播放模式
      val repeatMode = mediaController.repeatMode
      mainViewModel.updateRepeatMode(
        if (repeatMode == Player.REPEAT_MODE_ONE)
          Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_ONE
      )
    }

    binding.btnPlaylist.setOnClickListener {
      // 打开歌单列表
      navController.navigate(HomeFragmentDirections.actionPlayQueue())
    }

    binding.btnFavorite.setOnClickListener {
      // 收藏
      mainViewModel.addOrRemoveFavorite()
    }

    binding.btnQuality.setOnClickListener {
      // 修改音质
      val labels = MusicBridge.displayNames()
      var currentBridge = MusicBridge.getBridgeForLevel(SPConfig.currentBridge())
      val hasLossless = mainViewModel.musicModel.value.hasLossless
      if (
        (currentBridge == MusicBridge.FLAC_2000K || currentBridge == MusicBridge.HIRES) &&
          !hasLossless
      ) {
        currentBridge = MusicBridge.MP3_320K
      }
      val currentItem = MusicBridge.entries.indexOf(currentBridge)
      com.qymusic.app.widget.GlassDropdown.show(binding.btnQuality, labels.toList(), currentItem) { which ->
        if (which == currentItem) return@show
        SPConfig.setCurrentBridge(MusicBridge.entries[which].level)
        rePlay()
      }
    }

    binding.btnDownload.setOnClickListener {
      val labels = MusicBridge.displayNames()
      var currentBridgeLevel = MusicBridge.getBridgeForLevel(SPConfig.currentBridge())
      val hasLossless = mainViewModel.musicModel.value.hasLossless
      if (
        (currentBridgeLevel == MusicBridge.FLAC_2000K || currentBridgeLevel == MusicBridge.HIRES) &&
          !hasLossless
      ) {
        currentBridgeLevel = MusicBridge.MP3_320K
      }
      val currentItem = MusicBridge.entries.indexOf(currentBridgeLevel)
      val downloadLabels = labels.map { "下载 $it" }
      com.qymusic.app.widget.GlassDropdown.show(binding.btnDownload, downloadLabels, currentItem) { which ->
        val currentBridge = MusicBridge.entries[which]
        val musicModel = mainViewModel.musicModel.value
        if (musicModel.id == 0L) {
          toast("请选择有效音乐下载")
          return@show
        }
        Log.i(TAG, "download: $_downloadService, $musicModel, $currentBridge")
        _downloadService?.addDownload(musicModel, currentBridge)
        toast("已加入下载：${labels[which]}")
      }
    }
  }

  // ------------------------------------------------------------------ 跨设备同步

  /** 把遥控命令发给服务端（由正在出声的设备执行） */
  private fun sendSyncCommand(type: String, positionMs: Long? = null) {
    viewLifecycleOwner.lifecycleScope.launch {
      SyncRepository.command(type, positionMs = positionMs)
    }
  }

  /**
   * 同步状态变化：别的设备在出声时，播放页显示那台设备的歌，按钮变成遥控器。
   */
  private fun applySyncSnapshot(snapshot: SyncSnapshot?) {
    val synced = SPConfig.isAccountLoggedIn() && SyncRepository.isJoined
    val remote = if (synced) SyncRepository.remoteInfo(snapshot) else null

    binding.syncChip.isVisible = true
    run {
      // 设备胶囊：本机出声时淡淡的，别的设备出声时高亮
      binding.tvSyncDevice.text = if (remote == null) {
        "本机"
      } else {
        remote.deviceName
      }
      binding.ivSyncDevice.setImageResource(
        SyncUi.iconFor(remote?.deviceId, SyncRepository.snapshot.value)
      )
      SyncUi.stylePlayerDevice(binding.syncChip, binding.ivSyncDevice, binding.tvSyncDevice, remote != null)
    }

    val wasRemote = remoteInfo != null
    remoteInfo = remote
    // 远端出声时，下载 / 音质 / 循环 / 收藏 / 队列都是本机概念：置灰而不是隐藏，版面不跳
    setLocalActionsEnabled(remote == null)

    if (remote == null) {
      if (wasRemote) {
        restoreLocal()
      } else {
        updateMvButtonVisibility(binding.m)
      }
      return
    }
    renderRemote(remote)
  }

  /** 下载 / 音质 / 循环 / 收藏 / 队列这些只对本机播放有意义，远端出声时置灰 */
  private fun setLocalActionsEnabled(enabled: Boolean) {
    val alpha = if (enabled) 1f else 0.35f
    listOf(
      binding.btnDownload,
      binding.btnMode,
      binding.btnQuality,
      binding.btnFavorite,
    ).forEach {
      it.isEnabled = enabled
      it.alpha = alpha
    }
    binding.btnPlaylist.isEnabled = true
    binding.btnPlaylist.alpha = 1f
  }

  private fun renderRemote(remote: SyncRemoteInfo) {
    if (!isUserTrackProgress) {
      // 用户正在拖动进度时不要把滑块拽回去
      val track = remote.track
      val model = track?.toMusicModel() ?: MusicModel()
      model.currentPosition = remote.positionMs
      binding.m = model
      updateMvButtonVisibility(model)
      binding.musicSeekbar.max = ((track?.duration ?: 0L) * 1000L).toInt()
      binding.musicSeekbar.progress = remote.positionMs.toInt()
    }
    renderRemotePlayBtn(remote.playing)
  }

  private fun renderRemotePlayBtn(playing: Boolean) {
    binding.playLoading.isVisible = false
    binding.btnPlay.apply {
      val target = if (playing) TAG_PLAY else TAG_PAUSE
      if (tag != target) {
        tag = target
        icon = AppCompatResources.getDrawable(
          requireContext(),
          if (playing) R.drawable.baseline_pause_24 else R.drawable.baseline_play_arrow_24
        )
        background = AppCompatResources.getDrawable(
          requireContext(),
          R.drawable.bg_player_circle
        )
      }
    }
  }

  /** 出声设备切回本机后，用本机播放器状态重新渲染 */
  private fun restoreLocal() {
    binding.m = mainViewModel.musicModel.value
    updateMvButtonVisibility(binding.m)
    val controller = _mediaController ?: return
    val duration = controller.duration
    if (duration > 0) {
      binding.musicSeekbar.max = duration.toInt()
    }
    binding.musicSeekbar.progress = controller.currentPosition.toInt()
    updatePlayBtn(controller.isPlaying)
    if (controller.isPlaying) {
      runProgress()
    }
  }

  private fun handlePlayOrPause(v: View? = null): Boolean {
    // 播放状态修改
    if (mediaController.currentMediaItem == null) {
      // 可能网络问题没有播放信息
      val musicModel = mainViewModel.musicModel.value
      if (musicModel.id != 0L) {
        // 尝试重新播放
        rePlay()
        return true
      }
      toast("请先选择歌曲播放")
      return false
    }
    v?.let {
      ViewCompat.performHapticFeedback(it, HapticFeedbackConstantsCompat.CONTEXT_CLICK)
    }
    // 以「是否真的在播放」判断，和按钮图标保持一致。
    // 不能用 playWhenReady：缓冲阶段 isPlaying=false 但 playWhenReady 已为 true，
    // 原来用 Util.handlePlayPauseButtonAction 会把这次点击当成暂停，第一下点了没反应。
    if (mediaController.isPlaying) {
      mediaController.pause()
      mainViewModel.updateIsLoading(false)
    } else {
      // 立即显示转圈，不等播放器回调，避免切换/重试时先闪一下暂停图标
      mainViewModel.updateIsLoading(true)
      mediaController.startPlayback()
    }
    return true
  }

  private fun updateMvButtonVisibility(model: MusicModel?) {
    binding.btnMv.isVisible = model?.hasMv == 1 && model.mvId.isNotBlank()
  }

  /**
   * 打开当前歌曲的 MV。先暂停正在出声的一端，避免视频与音乐同时发声。
   * 三平台都由服务端统一解析地址，播放页只接收最终可播放的清晰度列表。
   */
  private fun openMv() {
    if (mvRequesting) return
    val model = binding.m ?: return
    if (model.hasMv != 1 || model.mvId.isBlank()) return

    if (remoteInfo?.playing == true) {
      sendSyncCommand("pause")
    }
    _mediaController?.pause()
    mvRequesting = true
    binding.btnMv.isEnabled = false

    scopeDialog {
      try {
        val info = Get<MvInfoModel>(Api.MV_INFO) {
          addQuery("source", model.source)
          addQuery("musicId", model.id)
          addQuery("sourceId", model.sourceId)
          addQuery("mvId", model.mvId)
          addQuery("name", model.name)
          addQuery("artist", model.artist)
          addQuery("cover", model.pic)
          when (model.source) {
            SPConfig.SOURCE_QQ -> addQuery("qqCookie", SPConfig.qqCookie())
            SPConfig.SOURCE_KUGOU -> addQuery("kgCookie", SPConfig.kugouCookie())
          }
        }.await()
        startActivity(
          Intent(requireContext(), MvPlayerActivity::class.java).putExtra(
            MvPlayerActivity.EXTRA_MV_JSON,
            Json.encodeToString(MvInfoModel.serializer(), info),
          )
        )
      } catch (error: Exception) {
        toast(error.message ?: "MV 加载失败")
      } finally {
        mvRequesting = false
        if (view != null) binding.btnMv.isEnabled = true
      }
    }
  }

  override fun onMusicFavoriteChanged(
    musicId: Long,
    source: String,
    isFavorite: Boolean
  ) {
    Log.i(TAG, "onMusicFavoriteChanged: $source:$musicId, isFavorite: $isFavorite")
    super.onMusicFavoriteChanged(musicId, source, isFavorite)
  }

  /**
   * 当 MetaData 修改时回调
   */
  override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
    Log.i(TAG, "onMediaMetadataChanged")
  }

  /**
   * 当播放媒体切换时调用，或开始重复播放某个媒体项目时调用
   */
  override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
    if (view == null) return
    Log.i(TAG, "onMediaItemTransition")
    if (mediaItem == null) {
      // 播放队列为空时不覆盖当前歌曲，避免底栏被意外隐藏
      return
    }
    if (remoteInfo != null) {
      // 远端在出声，界面显示的是那台设备的歌
      return
    }
    binding.musicSeekbar.max = 0//mediaItem?.mediaMetadata?.extras?.getInt("Duration") ?: 0
    // Log.i(TAG, "metaData: ${mediaController.duration}") // C.TIME_UNSET 媒体未准备返回这个
    binding.musicSeekbar.setProgress(0, true)
    binding.m =
      mediaItem.mediaMetadata.getMusicInfo() ?: MusicModel(name = getString(R.string.app_name))
    updateMvButtonVisibility(binding.m)
    scope {
      mainViewModel.updateMusicModel(binding.m!!)
    }
  }

  /**
   * 随机模式启用或关闭时调用
   */
  override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
    super.onShuffleModeEnabledChanged(shuffleModeEnabled)
  }

  /**
   * 循环模式改变时调用
   */
  override fun onRepeatModeChanged(repeatMode: Int) {
    mainViewModel.updateRepeatMode(repeatMode)
  }

  /**
   * 是否播放状态改变
   *
   * 当isPlaying（）的值更改时调用。
   *
   * 在缓冲中时，这里的 isPlaying 为 false 触发
   */
  override fun onIsPlayingChanged(isPlaying: Boolean) {
    Log.i(TAG, "onIsPlayingChanged: $isPlaying")
    mainViewModel.updateIsPlaying(isPlaying)
    updatePlayBtn(isPlaying)
  }

  override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
    updatePlayBtn(mediaController.isPlaying)
  }

  /**
   * 播放状态改变
   */
  override fun onPlaybackStateChanged(playbackState: Int) {
    if (view == null || _mediaController == null) return
    // 是否显示转圈统一由 updatePlayBtn 计算：playWhenReady 且还没真正 isPlaying
    updatePlayBtn(mediaController.isPlaying)
    if (mediaController.isPlaying) {
      // 正在播放中
    } else if (playbackState != Player.STATE_BUFFERING) {
      // 未播放的状态，缓存时状态是停止的，所以需要排除
    }
    when (playbackState) {
      Player.STATE_IDLE -> {
        // 空闲状态
        Log.i(TAG, "onPlaybackStateChanged: 空闲状态")
      }

      Player.STATE_READY -> {
        // 准备播放
        Log.i(TAG, "onPlaybackStateChanged: 已准备, duration: ${mediaController.duration}")
        val duration = mediaController.duration
        if (duration > 0) {
          binding.musicSeekbar.max = duration.toInt()
        }
      }

      Player.STATE_BUFFERING -> {
        // 缓存中
        Log.i(TAG, "onPlaybackStateChanged: 缓存中")
      }

      Player.STATE_ENDED -> {
        Log.i(TAG, "onPlaybackStateChanged: 已结束")
      }
    }
  }

  /**
   * 播放错误回调
   *
   * 重试 / 最终失败提示统一由 MusicService 处理，这里只收起转圈并记录日志，
   * 避免同一个错误弹两次 toast。
   */
  override fun onPlayerError(error: PlaybackException) {
    mainViewModel.updateIsLoading(false)
    Log.w(TAG, "播放错误: ${error.errorCodeName} ${error.message}", error)
  }

  private fun runProgress() {
    if (isRunningProgress) {
      Log.i(TAG, "isRunningProgress")
      return
    }
    isRunningProgress = true
    progressRunnable.run()
    Log.i(TAG, "runProgress")
    handle.postDelayed(progressRunnable, PROGRESS_UPDATE_INTERVAL)
  }

  /**
   * 更新播放按钮
   */
  private fun updatePlayBtn(isPlaying: Boolean) {
    if (view == null || _mediaController == null) return
    val remote = remoteInfo
    if (remote != null) {
      // 远端在出声：按钮反映那台设备的播放状态
      renderRemotePlayBtn(remote.playing)
      return
    }
    // playWhenReady 已经为 true、但播放器还没真正发声：正在解析 / 缓冲，保持转圈。
    // 结束（ENDED）不算加载，避免播完后一直转圈。
    val loading = mediaController.playWhenReady &&
      !isPlaying &&
      mediaController.playbackState != Player.STATE_ENDED
    mainViewModel.updateIsLoading(loading)
    binding.playLoading.isVisible = loading
    if (loading) {
      // 正在缓冲 / 准备：隐藏播放暂停图标，只留转圈，避免看起来点了没反应
      if (binding.btnPlay.tag != TAG_LOADING) {
        binding.btnPlay.tag = TAG_LOADING
        binding.btnPlay.icon = null
      }
      isRunningProgress = false
      return
    }
    binding.btnPlay.apply {
      if (isPlaying) {
        // 设置为播放的状态
        if (tag != TAG_PLAY) {
          tag = TAG_PLAY
          icon = AppCompatResources.getDrawable(requireContext(), R.drawable.baseline_pause_24)
          background = AppCompatResources.getDrawable(requireContext(), R.drawable.bg_player_circle)
        }
        runProgress()
      } else {
        // 设置为暂停的状态
        if (tag != TAG_PAUSE) {
          tag = TAG_PAUSE
          icon = AppCompatResources.getDrawable(requireContext(), R.drawable.baseline_play_arrow_24)
          background = AppCompatResources.getDrawable(requireContext(), R.drawable.bg_player_circle)
        }
        isRunningProgress = false
      }
    }
  }

  override fun onDestroyView() {
    isRunningProgress = false
    handle.removeCallbacks(progressRunnable)
    _mediaController?.removeListener(this)
    super.onDestroyView()
  }

}

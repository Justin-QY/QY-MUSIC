package com.qymusic.app.ui.fragment.play

import android.util.Log
import android.util.TypedValue
import android.widget.SeekBar
import androidx.lifecycle.lifecycleScope
import com.dirror.lyricviewx.OnPlayClickListener
import com.drake.net.scope.AndroidScope
import com.drake.net.utils.scopeNetLife
import com.drake.net.utils.withIO
import kotlinx.coroutines.launch
import com.qymusic.app.R
import com.qymusic.app.base.BaseMusicNavFragment
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentLyricsBinding
import com.qymusic.app.model.MusicModel
import com.qymusic.app.utils.DownloadHelper
import com.qymusic.app.utils.lyric.LyricUtils
import java.io.FileReader
import com.qymusic.app.sync.SyncRepository
import com.qymusic.app.sync.SyncUi
import com.qymusic.app.utils.startPlayback
import com.qymusic.app.ui.fragment.HomeFragmentDirections

/**
 * 歌词
 */
class LyricsFragment : BaseMusicNavFragment<FragmentLyricsBinding>(R.layout.fragment_lyrics) {

  companion object {

    private const val TAG = "LyricsFragment"

    /**
     * 普通行相对当前行的缩放比例。
     * 当前行使用用户设置的字号，普通行按比例缩小，放大字号后整体仍然协调。
     */
    private const val NORMAL_TEXT_SCALE = 0.8f
  }

  private var job: AndroidScope? = null

  /** 上一次加载歌词时的翻译开关，用于返回歌词页时按新设置重新拉取 */
  private var loadedWithTranslation = SPConfig.isLyricTranslationEnabled()
  private var loadedTrack: String? = null
  private var seeking = false
  override fun openMediaController() = true

  private fun control(type: String, position: Long? = null) {
    if (SyncRepository.isJoined) {
      viewLifecycleOwner.lifecycleScope.launch { SyncRepository.command(type, positionMs = position) }
    } else {
      when (type) {
        "play" -> mediaController.startPlayback()
        "pause" -> mediaController.pause()
        "prev" -> mediaController.seekToPreviousMediaItem()
        "next" -> mediaController.seekToNextMediaItem()
        "seek" -> mediaController.seekTo(position ?: 0L)
      }
    }
  }

  private fun renderControls() {
    val playing = SyncRepository.snapshot.value?.state?.playing ?: mainViewModel.isPlaying.value
    binding.lyricPlay.setImageResource(if (playing) R.drawable.baseline_pause_24 else R.drawable.baseline_play_arrow_24)
    binding.lyricPlay.contentDescription = if (playing) "暂停" else "播放"
    val model = SyncRepository.remoteInfo()?.track?.toMusicModel() ?: mainViewModel.musicModel.value
    binding.lyricTitle.text = model.name
    binding.lyricArtist.text = model.artist
    val duration = (model.duration.toLong() * 1000).coerceIn(0, Int.MAX_VALUE.toLong())
    binding.lyricSeekbar.max = duration.toInt()
    binding.lyricDuration.text = formatTime(duration)
  }

  private fun formatTime(position: Long): String =
    "%02d:%02d".format(position.coerceAtLeast(0) / 60000, position.coerceAtLeast(0) / 1000 % 60)

  private fun renderPosition(position: Long) {
    if (seeking) return
    binding.lyricViewX.updateTime(position)
    binding.lyricSeekbar.progress = position.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    binding.lyricPosition.text = formatTime(position)
  }

  override fun initView() {
    binding.lyricViewX.setDraggable(true, object : OnPlayClickListener {
      override fun onPlayClick(time: Long): Boolean {
        control("seek", time)
        return true
      }
    })

    applyLyricStyle()
    binding.lyricDevices.setOnClickListener { SyncUi.showDevicePicker(requireContext()) }
    binding.lyricQueue.setOnClickListener { navController.navigate(HomeFragmentDirections.actionPlayQueue()) }
    binding.lyricSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onStartTrackingTouch(seekBar: SeekBar?) { seeking = true }
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        if (fromUser) binding.lyricPosition.text = formatTime(progress.toLong())
      }
      override fun onStopTrackingTouch(seekBar: SeekBar?) {
        seeking = false
        val position = seekBar?.progress?.toLong() ?: 0L
        renderPosition(position)
        control("seek", position)
      }
    })
    binding.lyricPrev.setOnClickListener { control("prev") }
    binding.lyricNext.setOnClickListener { control("next") }
    binding.lyricPlay.setOnClickListener {
      val playing = SyncRepository.snapshot.value?.state?.playing ?: mainViewModel.isPlaying.value
      control(if (playing) "pause" else "play")
    }
  }

  override fun initData() {
    // 跟随 View 生命周期：避免视图重建后重复订阅、重复拉取歌词
    viewLifecycleOwner.lifecycleScope.launch {
      mainViewModel.musicModel.collect {
        if (it.id == 0L || SyncRepository.isRemoteActive) {
          return@collect
        }
        loadLyric(it)
        renderControls()
      }
    }

    viewLifecycleOwner.lifecycleScope.launch {
      mainViewModel.currentPosition.collect {
        if (!SyncRepository.isRemoteActive) renderPosition(it)
      }
    }
    viewLifecycleOwner.lifecycleScope.launch {
      SyncRepository.snapshot.collect { snapshot ->
        val remote = SyncRepository.remoteInfo(snapshot)
        remote?.track?.let { loadLyric(it.toMusicModel()) }
        remote?.let { renderPosition(it.positionMs) }
        renderControls()
      }
    }
    viewLifecycleOwner.lifecycleScope.launch { mainViewModel.isPlaying.collect { renderControls() } }

  }

  override fun onResume() {
    super.onResume()
    // 从「设置 · 歌词设置」返回时，字号立即生效；翻译开关变化则重新拉一次歌词
    applyLyricStyle()
    val current = SyncRepository.remoteInfo()?.track?.toMusicModel() ?: mainViewModel.musicModel.value
    if (current.id != 0L && loadedWithTranslation != SPConfig.isLyricTranslationEnabled()) {
      loadLyric(current)
    }
  }

  /**
   * 应用字号设置。
   *
   * LyricViewX 的两个 textSize 接口按 px 处理（库内部直接用 Paint.setTextSize），
   * 所以这里把设置里的 sp 换算成 px；当前行 = 设置字号，普通行 = 设置字号 * 0.8。
   */
  private fun applyLyricStyle() {
    val sizeSp = SPConfig.lyricFontSize().toFloat()
    val currentPx = spToPx(sizeSp)
    binding.lyricViewX.setCurrentTextSize(currentPx)
    binding.lyricViewX.setNormalTextSize(currentPx * NORMAL_TEXT_SCALE)
    // 翻译由服务端按开关把翻译行拼进歌词（LyricUtils 的 translate 参数），
    // LyricViewX 1.4.0-alpha02 没有暴露翻译绘制开关，这里不额外处理。
  }

  private fun spToPx(sp: Float): Float = TypedValue.applyDimension(
    TypedValue.COMPLEX_UNIT_SP,
    sp,
    resources.displayMetrics
  )

  private fun loadLyric(model: MusicModel) {
    val context = context ?: return
    val withTranslation = SPConfig.isLyricTranslationEnabled()
    val key = "${model.source}:${model.id}:${model.sourceId}:$withTranslation"
    if (loadedTrack == key) return
    loadedTrack = key
    job?.cancel()
    binding.lyricViewX.loadLyric("[00:00.00]正在加载歌词")

    job = scopeNetLife {

      val lyricFile = DownloadHelper.getLyricFilePath(context, model)

      val lyricContent = if (lyricFile.exists() && lyricFile.length() > 0) {
        withIO {
          val fileReader = FileReader(lyricFile)
          fileReader.readText().also {
            fileReader.close()
          }
        }
      } else {
        LyricUtils.getLyricContent(model)
      }

      if (loadedTrack != key) return@scopeNetLife
      binding.lyricViewX.loadLyric(
        if (lyricContent.isBlank()) "[00:00.00]暂无歌词" else lyricContent
      )
      loadedWithTranslation = withTranslation
    }.catch { error ->
      if (loadedTrack == key) {
        loadedTrack = null
        binding.lyricViewX.loadLyric("[00:00.00]暂时无法获取歌词")
      }
      Log.e(TAG, error.message.toString())
    }
  }
}

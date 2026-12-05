package com.qymusic.app.ui.fragment.play

import android.content.ComponentName
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.drake.brv.utils.bindingAdapter
import com.drake.brv.utils.linear
import com.drake.brv.utils.models
import com.drake.brv.utils.setup
import com.drake.engine.base.EngineBottomSheetDialogFragment
import com.drake.engine.utils.ScreenUtils
import com.drake.tooltip.toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.launch
import com.qymusic.app.R
import com.qymusic.app.databinding.FragmentPlayQueueBinding
import com.qymusic.app.model.MusicModel
import com.qymusic.app.service.MusicService
import com.qymusic.app.utils.getMusicInfo
import com.qymusic.app.sync.SyncRepository
import com.qymusic.app.sync.SyncTrack

/**
 * 播放队列。
 *
 * 支持：
 * - 点击切歌；
 * - 长按拖动调整播放顺序（直接同步到 MediaController）；
 * - 左右滑动或点删除按钮移除歌曲；
 * - 收藏；
 * - 当前播放项高亮并自动滚动到可见位置。
 */
class PlayQueueDialogFragment : EngineBottomSheetDialogFragment<FragmentPlayQueueBinding>(),
  Player.Listener {

  private lateinit var mediaController: MediaController

  private lateinit var touchHelper: ItemTouchHelper
  private var sharedVersion = -1L
  private var editingSharedQueue = false

  private fun saveSharedQueue() {
    val snapshot = SyncRepository.snapshot.value ?: return
    val models = queueModels().toList()
    val selected = models.indexOfFirst { it.isSelected }.coerceAtLeast(0)
    viewLifecycleOwner.lifecycleScope.launch {
      SyncRepository.command("setQueue", queue = models.map { SyncTrack.from(it) }, index = selected,
        positionMs = SyncRepository.remoteInfo()?.positionMs ?: snapshot.state.positionMs, playing = snapshot.state.playing)
    }
  }

  private suspend fun reloadSharedQueue(scroll: Boolean) {
    val queue = SyncRepository.refreshQueue() ?: return
    if (!SyncRepository.isJoined || view == null || editingSharedQueue) return
    sharedVersion = queue.version
    binding.playListRv.models = queue.queue.map { it.toMusicModel() }.toMutableList()
    syncCurrentSelection(scroll)
  }

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?
  ): View? {
    return inflater.inflate(R.layout.fragment_play_queue, container, false)
  }

  override fun onStart() {
    super.onStart()
    setBackgroundTransparent()
    behavior.peekHeight = ScreenUtils.getScreenHeight() / 2
  }

  override fun initData() {
    val sessionToken = SessionToken(
      requireContext(),
      ComponentName(requireContext(), MusicService::class.java)
    )
    val controllerFuture = MediaController.Builder(requireContext(), sessionToken).buildAsync()
    controllerFuture.addListener(
      {
        if (view == null) { controllerFuture.get().release(); return@addListener }
        mediaController = controllerFuture.get()
        mediaController.removeListener(this)
        mediaController.addListener(this)

        viewLifecycleOwner.lifecycleScope.launch {
          reloadQueue(scrollToCurrent = true)
        }
      },
      MoreExecutors.directExecutor()
    )
    viewLifecycleOwner.lifecycleScope.launch {
      SyncRepository.snapshot.collect { snapshot ->
        if (snapshot != null && !editingSharedQueue) {
          if (snapshot.state.queueVersion != sharedVersion) reloadSharedQueue(true)
          else syncCurrentSelection(false)
        }
      }
    }
  }

  override fun initView() {
    binding.btnClose.setOnClickListener {
      // 既可能由导航图（dialog destination）打开，也可能由工具栏菜单直接 show() 打开，
      // 后者不在 NavHost 里，findNavController() 会直接抛异常，这里做兜底 dismiss。
      val nav = runCatching { findNavController() }.getOrNull()
      if (nav?.currentDestination?.id == R.id.playQueueFragment) {
        nav.navigateUp()
      } else {
        dismissAllowingStateLoss()
      }
    }

    binding.btnExpand.setOnClickListener {
      behavior.state = if (behavior.state != BottomSheetBehavior.STATE_EXPANDED)
        BottomSheetBehavior.STATE_EXPANDED
      else BottomSheetBehavior.STATE_HALF_EXPANDED
    }

    binding.playListRv.linear().setup {
      addType<MusicModel>(R.layout.item_queue_music)

      R.id.item_music.onClick {
        if (SyncRepository.isJoined) {
          val index = modelPosition
          viewLifecycleOwner.lifecycleScope.launch { SyncRepository.command("playIndex", index = index) }
          return@onClick
        }
        if (!::mediaController.isInitialized) {
          return@onClick
        }
        val model = getModel<MusicModel>()
        if (model.isSelected) {
          return@onClick
        }
        mediaController.seekToDefaultPosition(modelPosition)
      }
    }.apply {
      singleMode = true
    }

    attachTouchHelper()
  }

  /** 从 MediaController 重新读取队列，用于首次进入 */
  private fun reloadQueue(scrollToCurrent: Boolean) {
    if (SyncRepository.isJoined) {
      viewLifecycleOwner.lifecycleScope.launch { reloadSharedQueue(scrollToCurrent) }
      return
    }
    if (!::mediaController.isInitialized) {
      return
    }
    val list = mutableListOf<MusicModel>()
    for (i in 0 until mediaController.mediaItemCount) {
      val mediaItem = mediaController.getMediaItemAt(i)
      val musicModel = mediaItem.mediaMetadata.getMusicInfo() ?: MusicModel(name = "未知音乐")
      musicModel.isSelected = false
      list.add(musicModel)
    }
    binding.playListRv.models = list
    syncCurrentSelection(scrollToCurrent)
  }

  // ------------------------------------------------------------------ 拖动 / 删除

  private fun attachTouchHelper() {
    val callback = object : ItemTouchHelper.SimpleCallback(
      ItemTouchHelper.UP or ItemTouchHelper.DOWN,
      ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
    ) {
      override fun onMove(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
        target: RecyclerView.ViewHolder,
      ): Boolean {
        val from = viewHolder.bindingAdapterPosition
        val to = target.bindingAdapterPosition
        if (!::mediaController.isInitialized ||
          from == RecyclerView.NO_POSITION ||
          to == RecyclerView.NO_POSITION ||
          from !in queueModels().indices ||
          to !in queueModels().indices
        ) {
          return false
        }
        val models = queueModels()
        if (SyncRepository.isJoined) editingSharedQueue = true
        else mediaController.moveMediaItem(from, to)
        models.add(to, models.removeAt(from))
        recyclerView.adapter?.notifyItemMoved(from, to)
        return true
      }

      override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
        val position = viewHolder.bindingAdapterPosition
        if (position == RecyclerView.NO_POSITION) {
          return
        }
        removeAt(position)
      }

      override fun getSwipeDirs(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
      ): Int {
        // 至少保留一首，避免把正在播放的歌滑掉后队列清空
        return if ((SyncRepository.isJoined && queueModels().size <= 1) ||
            (!SyncRepository.isJoined && ::mediaController.isInitialized && mediaController.mediaItemCount <= 1)) {
          0
        } else {
          super.getSwipeDirs(recyclerView, viewHolder)
        }
      }

      override fun isLongPressDragEnabled(): Boolean = true

      override fun clearView(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
      ) {
        super.clearView(recyclerView, viewHolder)
        if (editingSharedQueue) {
          editingSharedQueue = false
          saveSharedQueue()
        }
        recyclerView.post { syncCurrentSelection(scroll = false) }
      }
    }
    touchHelper = ItemTouchHelper(callback).also {
      it.attachToRecyclerView(binding.playListRv)
    }
  }

  private fun removeAt(position: Int) {
    if (SyncRepository.isJoined) {
      val models = queueModels()
      if (models.size <= 1 || position !in models.indices) { reloadQueue(false); return }
      val removedCurrent = models[position].isSelected
      models.removeAt(position)
      if (removedCurrent) models[position.coerceAtMost(models.lastIndex)].isSelected = true
      binding.playListRv.adapter?.notifyItemRemoved(position)
      saveSharedQueue()
      return
    }
    if (!::mediaController.isInitialized ||
      position !in queueModels().indices
    ) {
      return
    }
    if (mediaController.mediaItemCount <= 1) {
      // 滑动被拦截时的兜底：点删除按钮也不允许清空整个队列
      toast("播放队列至少保留一首")
      binding.playListRv.adapter?.notifyDataSetChanged()
      return
    }

    mediaController.removeMediaItem(position)
    queueModels().removeAt(position)
    binding.playListRv.adapter?.notifyItemRemoved(position)
    toast("已从播放队列移除")
    binding.playListRv.post { syncCurrentSelection(scroll = false) }
  }

  // ------------------------------------------------------------------ 选中态

  @Suppress("UNCHECKED_CAST")
  private fun queueModels(): MutableList<MusicModel> =
    binding.playListRv.models as MutableList<MusicModel>

  /**
   * 同步高亮 + 可选滚动到当前播放项。
   *
   * 拖动 / 删除后 MediaController 的内部索引会变化，这里统一按最新索引刷新。
   */
  private fun syncCurrentSelection(scroll: Boolean) {
    if (!::mediaController.isInitialized) {
      return
    }
    val models = queueModels()
    if (models.isEmpty()) {
      return
    }
    val current = if (SyncRepository.isJoined) SyncRepository.snapshot.value?.state?.index ?: 0
      else mediaController.currentMediaItemIndex
    // 只刷新选中项变化的两行，避免整表重绑
    val previous = models.indexOfFirst { it.isSelected }
    models.forEachIndexed { index, model ->
      model.isSelected = index == current
    }
    val adapter = binding.playListRv.bindingAdapter
    if (previous in models.indices) {
      adapter.notifyItemChanged(previous)
    }
    if (current in models.indices && current != previous) {
      adapter.notifyItemChanged(current)
    }

    if (current in models.indices) {
      runCatching { binding.playListRv.bindingAdapter.setChecked(current, true) }
      if (scroll) {
        (binding.playListRv.layoutManager as? LinearLayoutManager)
          ?.scrollToPositionWithOffset(current, 0)
      }
    }
  }

  override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
    if (!::mediaController.isInitialized) {
      return
    }
    binding.playListRv.post {
      syncCurrentSelection(scroll = true)
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    if (::mediaController.isInitialized)
      mediaController.removeListener(this)
  }

  override fun onDestroy() {
    // 弹窗自己创建的 MediaController 必须释放
    if (::mediaController.isInitialized) {
      mediaController.release()
    }
    super.onDestroy()
  }
}

package com.qymusic.app.ui.fragment.recommend

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import com.drake.brv.annotaion.DividerOrientation
import com.drake.brv.utils.dividerSpace
import com.drake.brv.utils.models
import com.drake.brv.utils.setup
import com.drake.engine.utils.dp
import com.drake.net.Get
import com.drake.net.cache.CacheMode
import com.drake.net.utils.scope
import com.drake.net.utils.scopeNet
import com.drake.tooltip.toast
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import com.qymusic.app.R
import com.qymusic.app.base.BaseMusicNavFragment
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentRecommendBinding
import com.qymusic.app.databinding.ItemListMusicBinding
import com.qymusic.app.databinding.ItemPlaylistBinding
import com.qymusic.app.databinding.ItemRankBinding
import com.qymusic.app.model.MusicModel
import com.qymusic.app.model.MusicRankMenuItemModel
import com.qymusic.app.model.MusicRankModel
import com.qymusic.app.model.Page
import com.qymusic.app.model.PlayListModel
import com.qymusic.app.model.PlayListTagModel
import com.qymusic.app.model.QueryPlayListParams
import com.qymusic.app.ui.activity.PlatformLoginActivity
import com.qymusic.app.ui.fragment.HomeFragmentDirections
import com.qymusic.app.utils.query
import com.qymusic.app.utils.removeAllItemDecorator

class RecommendFragment :
  BaseMusicNavFragment<FragmentRecommendBinding>(R.layout.fragment_recommend) {

  private val playListTagModels = mutableListOf<PlayListTagModel>()

  private val viewModel by viewModels<RecommendViewModel>()

  private companion object {
    /** 首页推荐内容缓存时长：5 分钟内切回首页不重复请求 */
    const val CLOUD_TTL_MS = 5 * 60 * 1000L

    /** 首页推荐歌曲条数 */
    const val CLOUD_SONG_LIMIT = 20

    /** 首页推荐歌单条数 */
    const val CLOUD_PLAYLIST_LIMIT = 6
  }

  /** 当前展示的云端平台；null 表示没有已登录平台 */
  private var cloudPlatform: String? = null
  private var cloudDataPlatform: String? = null
  private var cloudIdentity: String? = null
  private var showingPersonal = true
  private var cloudLoadedAt = 0L
  private var cloudJob: Job? = null

  private var cloudSongs: List<MusicModel> = emptyList()
  private var cloudLists: List<PlayListModel> = emptyList()

  /** 云端内容加载中 / 请求失败，用于空态提示 */
  private var cloudLoading = false
  private var cloudFailed = false
  private val accountPreferencesListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
    if (key in setOf(SPConfig.NETEASE_COOKIE, SPConfig.QQ_COOKIE, SPConfig.KUGOU_COOKIE, SPConfig.CATALOG_SOURCE)) {
      view?.post { if (view != null) refreshCloudMine() }
    }
  }

  /** 「我的云端」首次填充时做一次淡入，避免内容突然整块弹出 */
  private var cloudRevealed = false

  /** 首页首屏列表淡入只做一次 */
  private var playListRevealed = false
  private var rankRevealed = false

  override fun openMediaController(): Boolean {
    return true
  }

  override fun initData() {
    com.qymusic.app.utils.SpUtils.getSp(com.qymusic.app.utils.SpUtils.DEFAULT_KEY)
      .registerOnSharedPreferenceChangeListener(accountPreferencesListener)
    viewLifecycleOwner.lifecycleScope.launch {
      viewModel.tagsStateFlow.collect {
        playListTagModels.clear()
        playListTagModels.addAll(it)
        binding.tabPlaylistCate.removeAllTabs()
        playListTagModels.forEach { tag ->
          val tab = binding.tabPlaylistCate.newTab()
          tab.text = tag.name
          binding.tabPlaylistCate.addTab(tab, viewModel.currentTagStateFlow.value == tag.id)
        }
      }
    }

    viewLifecycleOwner.lifecycleScope.launch {
      viewModel.playListStateFlow.collect {
        val firstLoad = !playListRevealed && it.isNotEmpty()
        binding.recommendRv.models = it
        if (firstLoad) {
          playListRevealed = true
          revealView(binding.recommendRv, 40)
        }
      }
    }

    viewLifecycleOwner.lifecycleScope.launch {
      viewModel.rankMusicStateFlow.collect {
        val firstLoad = !rankRevealed && it.isNotEmpty()
        binding.rankRv.models = it
        if (firstLoad) {
          rankRevealed = true
          revealView(binding.rankRv, 120)
        }
      }
    }
  }

  /** 首屏内容淡入 + 轻微上移，避免数据到达时整块突然出现 */
  private fun revealView(view: View, startDelay: Long) {
    view.alpha = 0f
    view.translationY = 12.dp.toFloat()
    view.animate()
      .alpha(1f)
      .translationY(0f)
      .setStartDelay(startDelay)
      .setDuration(260)
      .setInterpolator(android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f))
      .start()
  }

  override fun onFirstLoad() {
    super.onFirstLoad()
  }

  private suspend fun loadData(cacheModel: CacheMode) = coroutineScope {
    val tags = async {
      Get<MutableList<PlayListTagModel>>(Api.catalog(Api.PLAYLIST_INDEX_TAGS)) {
        setCacheMode(cacheModel)
      }.await()
    }

    val ranks = async {
      Get<List<MusicRankModel>>(Api.catalog(Api.RANK_INDEX)) {
        setCacheMode(cacheModel)
      }.await().onEach {
        it.leader = it.leader.replace("酷狗", "")
      }
    }

    val playListModelData = async {
      Get<Page<PlayListModel>>(Api.catalog(Api.PLAYLIST_RECOMMEND)) {
        query(QueryPlayListParams(id = "rcm"))
        setCacheMode(cacheModel)
      }.await()
    }

    val playListTagModels = tags.await()
    playListTagModels.add(0, PlayListTagModel(name = "每日推荐"))
    viewModel.updateTagsState(playListTagModels)
    viewModel.updatePlayListState(playListModelData.await().data)
    viewModel.changeRankMusicState(ranks.await())
  }

  override fun initView() {
    binding.homeMode.addOnButtonCheckedListener { _, checkedId, checked ->
      if (checked) {
        showingPersonal = checkedId == R.id.mode_personal
        renderHomeMode()
      }
    }
    binding.refresh.onRefresh {
      // 下拉刷新时云端内容也强制重新拉取
      refreshCloudMine(force = true)
      scope {
        loadData(CacheMode.WRITE)
      }.preview {
        loadData(CacheMode.READ)
      }
    }.setEnableLoadMore(false)

    // 如果没有数据就触发重新加载
    if (viewModel.playListStateFlow.value.isEmpty()) {
      binding.refresh.showLoading()
    }

    binding.tvDownloaded.setOnClickListener {
      navController.navigate(HomeFragmentDirections.actionDownload())
    }

    binding.tvFavorite.setOnClickListener {
      navController.navigate(HomeFragmentDirections.actionFavorite())
    }

    binding.tvHistory.setOnClickListener {
      navController.navigate(HomeFragmentDirections.actionHistory())
    }

    // 云端内容为空 / 请求失败时，点空态文案直接重试
    binding.tvCloudEmpty.setOnClickListener {
      refreshCloudMine(force = true)
    }

    binding.recommendRv.removeAllItemDecorator().dividerSpace(10.dp, DividerOrientation.GRID)
      .setup {
        addType<PlayListModel>(R.layout.item_playlist)

        R.id.item_playlist.onClick {
          navController.navigate(HomeFragmentDirections.actionPlaylistInfo(getModel()))
        }
      }

    binding.rankRv.removeAllItemDecorator().dividerSpace(10.dp).setup {
      addType<MusicRankModel>(R.layout.item_rank)

      R.id.tv_leader.onClick {
        val model = getModel<MusicRankModel>()
        navController.navigate(
          HomeFragmentDirections.actionRankInfo(
            MusicRankMenuItemModel(
              name = model.leader,
              pic = model.pic,
              pub = model.pub,
              sourceId = model.id
            )
          )
        )
      }

      onCreate {
        getBinding<ItemRankBinding>().musicRv.setup {
          addType<MusicModel>(R.layout.item_list_rank)

          R.id.item_rank.onClick {
            val model = getModel<MusicModel>()
            addPlay(model)
          }
        }
      }

      onBind {
        val rankRv = getBinding<ItemRankBinding>().musicRv
        val list = getModel<MusicRankModel>().musicList
        // 嵌套列表只在数据真正变化时重绑：父项每次重绑都赋值会整表刷新
        val current: Any? = rankRv.models
        if (current !== list) {
          rankRv.models = list
        }
      }
    }

    binding.tabPlaylistCate.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
      override fun onTabSelected(tab: TabLayout.Tab) {
        val playListTag = playListTagModels.getOrNull(tab.position) ?: return
        if (!viewModel.changeCurrentTagState(playListTag.id)) {
          return
        }
        scopeNet {
          val url = if (tab.position == 0) Api.catalog(Api.PLAYLIST_RECOMMEND) else Api.catalog(Api.PLAYLIST_BY_TAG)
          val playListModelData = Get<Page<PlayListModel>>(url) {
            query(QueryPlayListParams(id = playListTag.id))
          }.await()
          viewModel.updatePlayListState(playListModelData.data)
        }
      }

      override fun onTabReselected(p0: TabLayout.Tab?) {
      }

      override fun onTabUnselected(p0: TabLayout.Tab?) {
      }
    })
  }

  // ------------------------------------------------------------------ 我的云端

  override fun onResume() {
    super.onResume()
    // 从云端页登录 / 退出后回到首页，立即同步云端内容
    refreshCloudMine()
  }

  override fun onDestroyView() {
    com.qymusic.app.utils.SpUtils.getSp(com.qymusic.app.utils.SpUtils.DEFAULT_KEY)
      .unregisterOnSharedPreferenceChangeListener(accountPreferencesListener)
    cloudJob?.cancel()
    cloudJob = null
    // 视图重建后容器是空的，下次 onResume 必须重新填充
    cloudDataPlatform = null
    cloudLoadedAt = 0L
    cloudLoading = false
    cloudFailed = false
    cloudRevealed = false
    playListRevealed = false
    rankRevealed = false
    super.onDestroyView()
  }

  /**
   * 根据已登录的平台展示首页「为你推荐」：
   * 登录后统一展示系统推荐歌曲 + 推荐歌单，不再展示我喜欢的音乐 / 我的歌单。
   */
  private fun refreshCloudMine(force: Boolean = false) {
    val platform = currentCloudPlatform()
    if (platform == null) {
      cloudJob?.cancel()
      cloudJob = null
      cloudPlatform = null
      cloudIdentity = null
      cloudDataPlatform = null
      cloudLoadedAt = 0L
      cloudSongs = emptyList()
      cloudLists = emptyList()
      cloudLoading = false
      cloudFailed = false
      cloudRevealed = false
      binding.cloudMine.isVisible = false
      renderHomeMode()
      return
    }

    // 换了平台或换了账号：先清掉旧内容，避免闪一下上个账号的数据
    val identity = "$platform:${cookieOf(platform)}"
    if (identity != cloudIdentity) {
      cloudJob?.cancel()
      cloudJob = null
      cloudDataPlatform = null
      cloudLoadedAt = 0L
      cloudSongs = emptyList()
      cloudLists = emptyList()
      cloudLoading = false
      cloudFailed = false
      cloudRevealed = false
      showingPersonal = true
      binding.homeMode.check(R.id.mode_personal)
    }
    cloudPlatform = platform
    cloudIdentity = identity

    binding.cloudMine.isVisible = true
    binding.tvCloudAccount.text = platformLabel(platform) + " · " +
      nickname(platform).ifBlank { platformLabel(platform) + "用户" }
    binding.tvCloudSongsTitle.text =
      if (platform == PlatformLoginActivity.PLATFORM_KUGOU) "推荐歌曲" else "每日推荐"
    binding.tvCloudListsTitle.text = "推荐歌单"
    renderHomeMode()

    // 先渲染已有内容，切回首页时不用等网络
    bindCloudSongList(binding.tvCloudSongsTitle, binding.llCloudSongs, cloudSongs)
    bindCloudPlaylists(cloudLists)
    updateCloudEmpty()

    val fresh = !cloudFailed && platform == cloudDataPlatform &&
      System.currentTimeMillis() - cloudLoadedAt < CLOUD_TTL_MS
    if (!force && fresh) {
      return
    }
    if (!force && cloudJob?.isActive == true) {
      return
    }
    cloudFailed = false
    cloudLoading = true
    updateCloudEmpty()
    loadCloudMine(platform)
  }

  private fun renderHomeMode() {
    binding.homeMode.isVisible = cloudPlatform != null
    binding.cloudMine.isVisible = cloudPlatform != null && showingPersonal
    binding.discoveryContent.isVisible = cloudPlatform == null || !showingPersonal
  }

  /** 空态：没有账号内容时给出加载 / 重试提示，避免只显示一行账号名 */
  private fun updateCloudEmpty() {
    val hasContent = cloudSongs.isNotEmpty() || cloudLists.isNotEmpty()
    binding.tvCloudEmpty.isVisible = !hasContent
    if (hasContent) {
      // 内容第一次到达时淡入，避免整块内容突然弹出
      revealCloudContent()
      return
    }
    binding.tvCloudEmpty.text = when {
      cloudLoading -> "正在获取云端内容…"
      cloudFailed -> "云端内容获取失败，点击重试"
      else -> "暂无云端内容，点击重试"
    }
  }

  private fun revealCloudContent() {
    if (cloudRevealed) {
      return
    }
    cloudRevealed = true
    binding.cloudMine.alpha = 0f
    binding.cloudMine.translationY = 10.dp.toFloat()
    binding.cloudMine.animate()
      .alpha(1f)
      .translationY(0f)
      .setDuration(260)
      .setInterpolator(android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f))
      .start()
  }

  private fun loadCloudMine(platform: String) {
    cloudJob?.cancel()
    cloudDataPlatform = platform
    val requestIdentity = cloudIdentity
    cloudJob = viewLifecycleOwner.lifecycleScope.launch {
      try {
        val cookie = cookieOf(platform)
        if (cookie.isBlank()) {
          finishCloudLoad(platform, failed = true)
          return@launch
        }
        val songUrl = when (platform) {
          PlatformLoginActivity.PLATFORM_QQ -> Api.QQ_RECOMMEND_SONGS
          PlatformLoginActivity.PLATFORM_KUGOU -> Api.KUGOU_RECOMMEND_SONGS
          else -> Api.NETEASE_RECOMMEND_SONGS
        }
        val playlistUrl = when (platform) {
          PlatformLoginActivity.PLATFORM_QQ -> Api.QQ_RECOMMEND_PLAYLISTS
          PlatformLoginActivity.PLATFORM_KUGOU -> Api.KUGOU_RECOMMEND_PLAYLISTS
          else -> Api.NETEASE_RECOMMEND_PLAYLISTS
        }
        val (songData, playlistData) = supervisorScope {
        val songs = async {
          Get<List<MusicModel>>(songUrl) {
            addQuery("cookie", cookie)
            addQuery("limit", CLOUD_SONG_LIMIT)
          }.await()
        }
        val playlists = async {
          Get<List<PlayListModel>>(playlistUrl) {
            addQuery("cookie", cookie)
            addQuery("limit", CLOUD_PLAYLIST_LIMIT)
          }.await()
        }
        awaitOrNull(songs) to awaitOrNull(playlists)
        }
        if (cloudDataPlatform != platform || requestIdentity != cloudIdentity || cookie != cookieOf(platform)) {
          return@launch
        }
        songData?.let {
          cloudSongs = it
          bindCloudSongList(binding.tvCloudSongsTitle, binding.llCloudSongs, it)
        }
        playlistData?.let {
          cloudLists = it
          bindCloudPlaylists(it)
        }
        if (songData != null || playlistData != null) {
          cloudLoadedAt = System.currentTimeMillis()
        }
        finishCloudLoad(platform, failed = songData == null || playlistData == null)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // 静默失败：保留已有内容，下拉刷新可重试
        if (requestIdentity == cloudIdentity) finishCloudLoad(platform, failed = true)
      }
    }
  }

  /** 结束一次云端加载；切平台后旧请求的结果直接丢弃 */
  private fun finishCloudLoad(platform: String, failed: Boolean) {
    if (cloudDataPlatform != platform) {
      return
    }
    cloudLoading = false
    if (failed) {
      cloudFailed = true
    }
    updateCloudEmpty()
  }

  /** await 单项数据：失败返回 null，不影响其它内容继续展示 */
  private suspend fun <T> awaitOrNull(deferred: Deferred<T>): T? = try {
    deferred.await()
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    null
  }

  /** 歌曲行：点击从当前歌曲开始连续播放最多 20 首，右侧按钮收藏 / 加入队列 */
  private fun bindCloudSongList(
    titleView: TextView,
    container: LinearLayout,
    source: List<MusicModel>,
  ) {
    val data = source.take(5)
    titleView.isVisible = data.isNotEmpty()
    container.removeAllViews()
    data.forEachIndexed { index, model ->
      val item = ItemListMusicBinding.inflate(layoutInflater, container, false)
      item.m = model
      item.executePendingBindings()
      item.root.setOnClickListener {
        val end = minOf(source.size, index + 20)
        addPlaylist(source.subList(index, end), true)
      }
      item.btnFavorite.setOnClickListener { mainViewModel.addOrRemoveFavorite(model) }
      item.btnAdd.setOnClickListener {
        addPlay(model, false)
        toast("${model.name}已添加到播放队列")
      }
      container.addView(item.root)
    }
  }

  /** 歌单卡片：一行三列，点击进入歌单详情 */
  private fun bindCloudPlaylists(source: List<PlayListModel>) {
    val data = source.take(3)
    binding.tvCloudListsTitle.isVisible = data.isNotEmpty()
    binding.llCloudLists.removeAllViews()
    if (data.isEmpty()) {
      return
    }
    val row = LinearLayout(requireContext()).apply {
      orientation = LinearLayout.HORIZONTAL
    }
    data.forEachIndexed { index, model ->
      val item = ItemPlaylistBinding.inflate(layoutInflater, row, false)
      item.m = model
      item.executePendingBindings()
      item.root.setOnClickListener {
        navController.navigate(HomeFragmentDirections.actionPlaylistInfo(model))
      }
      val params = LinearLayout.LayoutParams(
        0,
        ViewGroup.LayoutParams.WRAP_CONTENT,
        1f
      )
      if (index < data.lastIndex) {
        params.marginEnd = 12.dp
      }
      row.addView(item.root, params)
    }
    binding.llCloudLists.addView(row)
  }

  /**
   * 首页个性化推荐跟随「首页曲库」：只有当前曲库对应的平台已登录时才展示。
   * 曲库是网易云但只登录了 QQ 时，首页仍显示网易云的通用内容，不混入其它账号的推荐。
   */
  private fun currentCloudPlatform(): String? {
    val platform = when (SPConfig.catalogSource()) {
      SPConfig.SOURCE_QQ -> PlatformLoginActivity.PLATFORM_QQ
      SPConfig.SOURCE_KUGOU -> PlatformLoginActivity.PLATFORM_KUGOU
      else -> PlatformLoginActivity.PLATFORM_NETEASE
    }
    return platform.takeIf { isCloudLoggedIn(it) }
  }

  private fun isCloudLoggedIn(platform: String): Boolean = when (platform) {
    PlatformLoginActivity.PLATFORM_QQ -> SPConfig.isQqLoggedIn()
    PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.isKugouLoggedIn()
    else -> SPConfig.isNeteaseLoggedIn()
  }

  private fun platformLabel(platform: String): String = when (platform) {
    PlatformLoginActivity.PLATFORM_QQ -> "QQ音乐"
    PlatformLoginActivity.PLATFORM_KUGOU -> "酷狗"
    else -> "网易云"
  }

  private fun nickname(platform: String): String = when (platform) {
    PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqNickname()
    PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouNickname()
    else -> SPConfig.neteaseNickname()
  }

  private fun cookieOf(platform: String): String = when (platform) {
    PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqCookie()
    PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouCookie()
    else -> SPConfig.neteaseCookie()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
  }

}

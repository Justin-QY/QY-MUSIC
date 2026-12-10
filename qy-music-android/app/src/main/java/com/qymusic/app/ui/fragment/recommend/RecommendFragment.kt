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
import com.drake.net.Post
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
import com.qymusic.app.model.PersonalHomeFeed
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

  private var personalFeed: PersonalHomeFeed? = null
  private var cloudMessage = ""

  /** 云端内容加载中 / 请求失败，用于空态提示 */
  private var cloudLoading = false
  private var cloudFailed = false
  private val accountPreferencesListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
    if (key in setOf(SPConfig.NETEASE_COOKIE, SPConfig.QQ_COOKIE, SPConfig.KUGOU_COOKIE, SPConfig.CATALOG_SOURCE, SPConfig.PERSONAL_HOME_ENABLED, SPConfig.NETEASE_UID, SPConfig.QQ_UIN, SPConfig.KUGOU_UID)) {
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
        cloudPlatform?.let { SPConfig.setPersonalHomeTab(it, userIdOf(it), showingPersonal) }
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
    val platform = if (SPConfig.personalHomeEnabled()) currentCloudPlatform() else null
    if (platform == null) {
      cloudJob?.cancel()
      cloudJob = null
      cloudPlatform = null
      cloudIdentity = null
      cloudDataPlatform = null
      cloudLoadedAt = 0L
      personalFeed = null
      cloudMessage = ""
      renderPersonalFeed()
      cloudLoading = false
      cloudFailed = false
      cloudRevealed = false
      binding.cloudMine.isVisible = false
      renderHomeMode()
      return
    }

    // 换了平台或换了账号：先清掉旧内容，避免闪一下上个账号的数据
    val identity = "$platform:${userIdOf(platform)}:${cookieOf(platform)}"
    if (identity != cloudIdentity) {
      cloudPlatform = null // 恢复新账号页签时不把状态写进上一个账号。
      cloudJob?.cancel()
      cloudJob = null
      cloudDataPlatform = null
      cloudLoadedAt = 0L
      personalFeed = null
      cloudMessage = ""
      renderPersonalFeed()
      cloudLoading = false
      cloudFailed = false
      cloudRevealed = false
      showingPersonal = SPConfig.personalHomeTab(platform, userIdOf(platform))
      binding.homeMode.check(if (showingPersonal) R.id.mode_personal else R.id.mode_discover)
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
    renderPersonalFeed()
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
    val hasContent = personalFeed?.sections?.isNotEmpty() == true
    binding.tvCloudEmpty.isVisible = !hasContent || cloudMessage.isNotBlank()
    if (hasContent) {
      // 内容第一次到达时淡入，避免整块内容突然弹出
      revealCloudContent()
    }
    binding.tvCloudEmpty.text = when {
      cloudLoading -> "正在获取云端内容…"
      cloudMessage.isNotBlank() -> cloudMessage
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
    val cookie = cookieOf(platform)
    val uid = userIdOf(platform)
    cloudJob = viewLifecycleOwner.lifecycleScope.launch {
      try {
        val url = when (platform) {
          PlatformLoginActivity.PLATFORM_QQ -> Api.QQ_HOME
          PlatformLoginActivity.PLATFORM_KUGOU -> Api.KUGOU_HOME
          else -> Api.NETEASE_HOME
        }
        val feed = Post<PersonalHomeFeed>(url) {
          json("cookie" to cookie, "userId" to uid, "refresh" to true)
          addHeader("Cache-Control", "no-store")
        }.await()
        if (requestIdentity != cloudIdentity || cookie != cookieOf(platform) || uid != userIdOf(platform)) return@launch
        cloudLoading = false
        cloudFailed = feed.status !in setOf("ready", "partial")
        cloudMessage = feed.message
        if (feed.status == "expired" || feed.userId != 0L && feed.userId != uid) {
          personalFeed = null
          cloudMessage = "登录状态已变更，请到云端页重新登录"
        } else if (feed.userId == uid && feed.sections.isNotEmpty()) {
          personalFeed = feed
          cloudLoadedAt = System.currentTimeMillis()
        }
        renderPersonalFeed()
        updateCloudEmpty()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (requestIdentity != cloudIdentity) return@launch
        cloudLoading = false
        cloudFailed = true
        cloudMessage = "个人推荐暂时无法加载，点击重试"
        updateCloudEmpty()
      }
    }
  }

  private fun renderPersonalFeed() {
    binding.tvCloudSongsTitle.isVisible = false
    binding.tvCloudListsTitle.isVisible = false
    binding.llCloudSongs.removeAllViews()
    binding.llCloudLists.removeAllViews()
    PersonalHomeRenderer(binding.personalSections,
      play = { addPlaylist(it, true) },
      openPlaylist = { navController.navigate(HomeFragmentDirections.actionPlaylistInfo(it)) },
      enqueue = { addPlay(it, false); toast("已添加到播放队列") },
    ).render(personalFeed)
  }

  private fun userIdOf(platform: String): Long = when (platform) {
    PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqUin().removePrefix("o").toLongOrNull() ?: 0L
    PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouUid()
    else -> SPConfig.neteaseUid()
  }

  private fun currentCloudPlatform(): String? {
    val platform = when (SPConfig.catalogSource()) {
      SPConfig.SOURCE_QQ -> PlatformLoginActivity.PLATFORM_QQ
      SPConfig.SOURCE_KUGOU -> PlatformLoginActivity.PLATFORM_KUGOU
      SPConfig.SOURCE_SODA -> null
      else -> PlatformLoginActivity.PLATFORM_NETEASE
    }
    return platform?.takeIf { cookieOf(it).isNotBlank() && userIdOf(it) > 0 }
  }

  private fun platformLabel(platform: String) = when (platform) {
    PlatformLoginActivity.PLATFORM_QQ -> "QQ音乐"
    PlatformLoginActivity.PLATFORM_KUGOU -> "酷狗音乐"
    else -> "网易云"
  }

  private fun nickname(platform: String) = when (platform) {
    PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqNickname()
    PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouNickname()
    else -> SPConfig.neteaseNickname()
  }

  private fun cookieOf(platform: String) = when (platform) {
    PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqCookie()
    PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouCookie()
    else -> SPConfig.neteaseCookie()
  }
}

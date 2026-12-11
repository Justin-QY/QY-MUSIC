package com.qymusic.app.ui.fragment.cloud

import android.content.Intent
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.core.view.MenuProvider
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CircleCrop
import com.drake.engine.utils.dp
import com.drake.net.Get
import com.drake.tooltip.toast
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import com.qymusic.app.R
import com.qymusic.app.base.BaseMusicAppbarFragment
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentCloudBinding
import com.qymusic.app.databinding.ItemDailyPlaylistBinding
import com.qymusic.app.databinding.ItemGridArtistBinding
import com.qymusic.app.databinding.ItemListMusicBinding
import com.qymusic.app.databinding.ItemPlaylistBinding
import com.qymusic.app.model.ArtistModel
import com.qymusic.app.model.MusicModel
import com.qymusic.app.model.PlayListModel
import com.qymusic.app.ui.activity.PlatformLoginActivity
import com.qymusic.app.utils.CloudDataCache
import com.qymusic.app.utils.CloudRepository
import com.qymusic.app.utils.SodaApi
import com.qymusic.app.utils.SleepTimerDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * 云端模块：支持网易云 / QQ 音乐 / 酷狗概念版 / 汽水，可同时绑定，
 * 切换平台显示该平台的我喜欢的音乐与收藏歌单。
 */
class CloudFragment : BaseMusicAppbarFragment<FragmentCloudBinding>(R.layout.fragment_cloud),
    MenuProvider {

    private companion object {
        const val DATA_TTL_MS = 60_000L
        const val QR_TIMEOUT_MS = 180_000L
        const val PLAY_QUEUE_TAG = "play_queue_dialog"

        /** 酷狗签到卡默认副标题，接口未返回或查询失败时兜底 */
        const val KUGOU_VIP_HINT = "每天可领取畅听 VIP 与概念版升级奖励"
    }

    private var platform = PlatformLoginActivity.PLATFORM_NETEASE
    private var firstResume = true

    /** 当前平台数据缓存，避免每次 onResume 都重新请求 */
    private var loadedPlatform: String? = null
    private var loadedAt = 0L

    /** 当前在跑的数据请求；切平台时取消上一个，避免旧结果覆盖新平台 */
    private var loadJob: kotlinx.coroutines.Job? = null
    private var loadPlatform: String? = null

    /** 酷狗签到卡副标题缓存（会员状态 / 今日签到状态） */
    private var kugouVipStatusText: String? = null
    private var kugouVipStatusCookie: String? = null
    private var kugouVipStatusAt = 0L
    private var kugouVipStatusJob: kotlinx.coroutines.Job? = null

    private var loginDialog: android.app.Dialog? = null
    private var qrJob: kotlinx.coroutines.Job? = null
    private var smsCountdownJob: kotlinx.coroutines.Job? = null

    private val loginLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == android.app.Activity.RESULT_OK) {
                // WebView 登录可能换了账号，旧缓存先清掉，避免先闪一下上个账号的数据
                CloudRepository.clearPlatform(platform)
                invalidateData()
                refreshUi()
                askSwitchCatalog(platform)
            }
        }

    /** 登录成功只根据切换曲库开关决定是否切换；个人推荐由独立开关控制。 */
    private fun askSwitchCatalog(loginPlatform: String) {
        // 汽水当前只接入搜索、播放、歌词与个人歌单，不提供首页普通推荐流。
        // 登录后保留原首页曲库，避免切到没有推荐/榜单的汽水首页。
        if (loginPlatform == PlatformLoginActivity.PLATFORM_SODA) return
        if (!SPConfig.switchCatalogOnLogin()) return
        SPConfig.setCatalogSource(SPConfig.catalogSourceOf(loginPlatform))
        if (isAdded && view != null) reloadHomeWithNewCatalog()
    }

    /** 回到首页并强制重建，保证首页、榜单等按新曲库重新拉取数据 */
    private fun reloadHomeWithNewCatalog() {
        try {
            val navOptions = androidx.navigation.NavOptions.Builder()
                .setPopUpTo(R.id.homeFragment, true)
                .setLaunchSingleTop(true)
                .build()
            navController.navigate(R.id.homeFragment, null, navOptions)
        } catch (e: Exception) {
            // 兜底：导航失败时至少重建 Activity
            try {
                requireActivity().recreate()
            } catch (ignored: Exception) {
            }
        }
    }

    override fun isAddScrollView(): Boolean = true

    override fun openMediaController(): Boolean = true

    /** 「我喜欢的音乐」当前展示的数据，供基类同步播放中 / 收藏状态 */
    private val likedModels = mutableListOf<MusicModel>()

    private var boundLiked: List<MusicModel> = emptyList()
    private var boundDaily: List<PlayListModel> = emptyList()
    private var boundPlaylists: List<PlayListModel> = emptyList()
    private var boundArtists: List<ArtistModel> = emptyList()

    override fun getMusicModels(): List<Any?>? = likedModels

    override fun initView() {
        requireActivity().addMenuProvider(this, viewLifecycleOwner, Lifecycle.State.RESUMED)

        // 云端页每块列表都很小（5~10 条），直接填充普通容器：
        // 原来 4 个 RecyclerView 嵌在 NestedScrollView 里，每次布局都要重复测量全部子项，
        // 滚动和展开底栏时都会跟着重排。
        binding.itemPlatformNetease.setOnClickListener {
            selectPlatform(PlatformLoginActivity.PLATFORM_NETEASE)
        }
        binding.itemPlatformQq.setOnClickListener { selectPlatform(PlatformLoginActivity.PLATFORM_QQ) }
        binding.itemPlatformKugou.setOnClickListener { selectPlatform(PlatformLoginActivity.PLATFORM_KUGOU) }
        binding.itemPlatformSoda.setOnClickListener { selectPlatform(PlatformLoginActivity.PLATFORM_SODA) }

        binding.btnLogin.setOnClickListener { showLoginDialog() }
        binding.btnLogout.setOnClickListener { logout() }
        binding.btnGoSetting.setOnClickListener {
            navigateToDestination(R.id.settingFragment)
        }
        binding.btnKugouCheckin.setOnClickListener { checkKugouVip() }
        binding.tvMoreLiked.setOnClickListener { openAll("liked") }
        binding.tvMorePlaylists.setOnClickListener { openAll("playlists") }
        binding.tvMoreArtists.setOnClickListener { openAll("artists") }
        binding.tvMoreAlbums.setOnClickListener { openAll(if (showPurchasedAlbums) "albums_purchased" else "albums_favorites") }
        binding.toggleAlbums.check(R.id.btn_album_favorites)
        binding.toggleAlbums.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            showPurchasedAlbums = id == R.id.btn_album_purchased
            renderAlbums()
        }
    }

    override fun initData() {
    }

    // ------------------------------------------------------------------ 列表填充
    // 云端页四块数据分别只有 5 / 10 / 6 / 6 条，直接用普通容器填充，
    // 比嵌套 RecyclerView（在 NestedScrollView 里会被反复测量）更省布局开销。

    private fun clearLists() {
        bindLiked(emptyList())
        bindDaily(emptyList())
        bindPlaylists(emptyList())
        bindArtists(emptyList())
        albumShelf = null
        albumJob?.cancel()
        binding.llAlbums.removeAllViews()
    }

    private var showPurchasedAlbums = false
    private var albumShelf: com.qymusic.app.model.UserAlbumShelf? = null
    private var albumJob: kotlinx.coroutines.Job? = null

    private fun loadAlbums(force: Boolean) {
        if (platform == PlatformLoginActivity.PLATFORM_SODA) {
            albumJob?.cancel()
            albumShelf = null
            binding.llAlbums.removeAllViews()
            return
        }
        val target = platform
        CloudRepository.cachedAlbums(target)?.let { albumShelf = it; renderAlbums() } ?: run {
            albumShelf = null; binding.llAlbums.removeAllViews(); binding.tvAlbumsState.isVisible = true
            binding.tvAlbumsState.text = "正在读取专辑…"
        }
        albumJob?.cancel()
        albumJob = viewLifecycleOwner.lifecycleScope.launch {
            val shelf = try { CloudRepository.albums(target, force) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { com.qymusic.app.model.UserAlbumShelf(message = e.message ?: "专辑读取失败，请稍后重试") }
            if (platform != target || !isLogged(target)) return@launch
            albumShelf = shelf
            renderAlbums()
        }
    }

    private fun renderAlbums() {
        if (view == null) return
        val shelf = albumShelf ?: return
        val supported = if (showPurchasedAlbums) shelf.purchasedSupported else shelf.favoritesSupported
        val list = if (showPurchasedAlbums) shelf.purchased else shelf.favorites
        val failed = shelf.status == "expired" || shelf.status == "unavailable" && !shelf.favoritesSupported && !shelf.purchasedSupported
        val message = when {
            failed -> shelf.message.ifBlank { "专辑读取失败，请稍后重试" }
            !supported -> "${platformName()}暂不提供${if (showPurchasedAlbums) "已购" else "收藏"}专辑读取"
            showPurchasedAlbums && shelf.status == "partial" -> shelf.message.ifBlank { "已购专辑暂时无法读取" }
            list.isEmpty() -> if (showPurchasedAlbums) "还没有已购专辑" else "还没有收藏专辑"
            else -> ""
        }
        binding.tvAlbumsState.text = message
        binding.tvAlbumsState.isVisible = message.isNotEmpty()
        binding.tvMoreAlbums.isVisible = message.isEmpty() && list.size > 6
        val shown = if (message.isEmpty()) list.take(6) else emptyList()
        bindGrid(binding.llAlbums, shown.size) { index ->
            val model = shown[index]
            val item = com.qymusic.app.databinding.ItemUserAlbumBinding.inflate(layoutInflater, binding.llAlbums, false)
            item.m = model
            item.executePendingBindings()
            item.root.setOnClickListener { navController.navigate(R.id.albumInfoFragment, bundleOf("album" to model)) }
            item.root
        }
    }

    override fun onDestroyView() {
        // 视图重建（如旋转屏幕）后容器是空的，必须让下次绑定重新填充，
        // 不能因为「数据没变」直接跳过。
        boundLiked = emptyList()
        boundDaily = emptyList()
        boundPlaylists = emptyList()
        boundArtists = emptyList()
        super.onDestroyView()
    }

    /** 「我喜欢的音乐」：点击整行播放，右侧按钮收藏 / 加入队列 */
    private fun bindLiked(source: List<MusicModel>) {
        val data = source.toList()
        likedModels.clear()
        likedModels.addAll(data)
        if (data == boundLiked) {
            return
        }
        boundLiked = data

        val container = binding.llLiked
        container.removeAllViews()
        data.forEachIndexed { index, model ->
            val item = ItemListMusicBinding.inflate(layoutInflater, container, false)
            item.m = model
            item.executePendingBindings()
            item.root.setOnClickListener {
                // 与原来的列表行为一致：从当前歌曲开始连续播放最多 20 首
                val end = minOf(data.size, index + 20)
                addPlaylist(data.subList(index, end), true)
            }
            item.btnFavorite.setOnClickListener { mainViewModel.addOrRemoveFavorite(model) }
            item.btnAdd.setOnClickListener {
                addPlay(model, false)
                toast("${model.name}已添加到播放队列")
            }
            container.addView(item.root)
        }
    }

    /** 每日推荐歌单：横向小卡片 */
    private fun bindDaily(source: List<PlayListModel>) {
        val data = source.toList()
        if (data == boundDaily) {
            return
        }
        boundDaily = data

        val container = binding.llDailyPlaylists
        container.removeAllViews()
        data.forEach { model ->
            val item = ItemDailyPlaylistBinding.inflate(layoutInflater, container, false)
            item.m = model
            item.executePendingBindings()
            item.root.setOnClickListener {
                navController.navigate(
                    R.id.playlistInfoFragment,
                    bundleOf("playlist" to model)
                )
            }
            container.addView(item.root)
        }
    }

    /** 我创建 / 收藏的歌单：三列网格 */
    private fun bindPlaylists(source: List<PlayListModel>) {
        val data = source.toList()
        if (data == boundPlaylists) {
            return
        }
        boundPlaylists = data
        bindGrid(binding.llPlaylists, data.size) { index ->
            val model = data[index]
            val item = ItemPlaylistBinding.inflate(layoutInflater, binding.llPlaylists, false)
            item.m = model
            item.executePendingBindings()
            item.root.setOnClickListener {
                navController.navigate(
                    R.id.playlistInfoFragment,
                    bundleOf("playlist" to model)
                )
            }
            item.root
        }
    }

    /** 收藏歌手（仅网易云）：三列网格 */
    private fun bindArtists(source: List<ArtistModel>) {
        val data = source.toList()
        if (data == boundArtists) {
            return
        }
        boundArtists = data
        bindGrid(binding.llArtists, data.size) { index ->
            val model = data[index]
            val item = ItemGridArtistBinding.inflate(layoutInflater, binding.llArtists, false)
            item.m = model
            item.executePendingBindings()
            item.root.setOnClickListener {
                navController.navigate(
                    R.id.artistInfoFragment,
                    bundleOf("artist" to model)
                )
            }
            item.root
        }
    }

    /**
     * 三列网格填充：每行一个水平 LinearLayout，子项等分宽度。
     * 不足三列的行按实际数量排布，右侧自然留白（与 GridLayoutManager 一致）。
     */
    private fun bindGrid(container: LinearLayout, count: Int, create: (Int) -> View) {
        container.removeAllViews()
        val gap = 12.dp
        // 固定三列：最后一行不足三个时用占位 View 补齐，保证每项宽度一致
        val rows = (count + 2) / 3
        for (rowIndex in 0 until rows) {
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            repeat(3) { column ->
                val itemIndex = rowIndex * 3 + column
                val child = if (itemIndex < count) {
                    create(itemIndex)
                } else {
                    View(requireContext())
                }
                val params = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
                // 列之间留出间距，最后一列不占右边距
                if (column < 2) {
                    params.marginEnd = gap
                }
                row.addView(child, params)
            }
            val rowParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            // 行之间留出间距，最后一行不占下边距
            if (rowIndex < rows - 1) {
                rowParams.bottomMargin = gap
            }
            container.addView(row, rowParams)
        }
    }

    override fun onResume() {
        super.onResume()
        if (firstResume) {
            firstResume = false
            val enabled = SPConfig.enabledCloudPlatforms()
            if (platform !in enabled) {
                platform = enabled.first()
            }
            if (!isLogged(platform)) {
                // 自动切到已登录且已启用的平台（按保存的排序取第一个）
                enabled.firstOrNull { isLogged(it) }
                    ?.let { platform = it }
            }
        }
        refreshUi()
    }

    private fun selectPlatform(target: String) {
        if (target == platform) {
            return
        }
        // 设置里被关闭的平台即使芯片还残留在布局里也不响应
        if (!SPConfig.isCloudPlatformEnabled(target)) {
            return
        }
        platform = target
        refreshUi()
    }

    private fun refreshUi() {
        val platforms = SPConfig.enabledCloudPlatforms()
        val hasPlatform = platforms.isNotEmpty()

        // 当前平台被关闭时自动切到第一个启用平台
        if (hasPlatform && platform !in platforms) {
            platform = platforms.first()
            loadJob?.cancel()
            invalidateData()
        }

        // 只有一个平台时不需要切换，直接隐藏整条胶囊
        binding.togglePlatform.isVisible = hasPlatform && platforms.size > 1
        binding.cardNoPlatform.isVisible = !hasPlatform
        orderChips(platforms)

        if (!hasPlatform) {
            binding.cardLogin.isVisible = false
            binding.cardProfile.isVisible = false
            binding.cardKugouVip.isVisible = false
            binding.groupContent.isVisible = false
            clearLists()
            return
        }

        val logged = isLogged(platform)
        binding.cardLogin.visibility = if (logged) View.GONE else View.VISIBLE
        binding.cardProfile.visibility = if (logged) View.VISIBLE else View.GONE
        binding.groupContent.visibility = if (logged) View.VISIBLE else View.GONE

        // 酷狗签到卡：仅当前平台为酷狗且已登录时显示
        val showKugouVip = logged && platform == PlatformLoginActivity.PLATFORM_KUGOU
        binding.cardKugouVip.isVisible = showKugouVip
        if (showKugouVip) {
            binding.tvKugouVipState.text = kugouVipStateText()
            refreshKugouVipStatus()
        } else {
            binding.tvKugouVipState.text = KUGOU_VIP_HINT
        }

        styleChip(
            binding.itemPlatformNetease,
            binding.labelPlatformNetease,
            PlatformLoginActivity.PLATFORM_NETEASE,
        )
        styleChip(
            binding.itemPlatformQq,
            binding.labelPlatformQq,
            PlatformLoginActivity.PLATFORM_QQ,
        )
        styleChip(
            binding.itemPlatformKugou,
            binding.labelPlatformKugou,
            PlatformLoginActivity.PLATFORM_KUGOU,
        )
        styleChip(
            binding.itemPlatformSoda,
            binding.labelPlatformSoda,
            PlatformLoginActivity.PLATFORM_SODA,
        )
        binding.btnLogin.text = "登录" + platformName()
        val brand = brandColor(platform)
        binding.btnLogin.background = loginButtonBackground(brand)
        binding.btnLogin.setTextColor(blendColor(brand, android.graphics.Color.BLACK, 0.18f))

        val isNetease = platform == PlatformLoginActivity.PLATFORM_NETEASE
        val isSoda = platform == PlatformLoginActivity.PLATFORM_SODA

        // 平台身份与能力标签按实际接入范围展示，不把暂不可用的数据写成已支持。
        binding.imgLoginPlatform.setImageResource(platformIcon(platform))
        binding.imgLoginPlatform.contentDescription = platformFullName()
        binding.tvLoginCardTitle.text = platformFullName()
        binding.tvLoginState.text = "未登录"
        binding.tagPlaylists.text = if (isSoda) "个人歌单" else "歌单"
        binding.tagLiked.isVisible = !isSoda
        binding.tagArtists.isVisible = isNetease
        binding.tagAlbums.isVisible = !isSoda
        val capabilityParams = binding.tagPlaylists.layoutParams as LinearLayout.LayoutParams
        if (isSoda) {
            capabilityParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
            capabilityParams.weight = 0f
            binding.tagPlaylists.setPaddingRelative(18.dp, 7.dp, 18.dp, 7.dp)
        } else {
            capabilityParams.width = 0
            capabilityParams.weight = 1f
            binding.tagPlaylists.setPaddingRelative(0, 7.dp, 0, 7.dp)
        }
        binding.tagPlaylists.layoutParams = capabilityParams
        binding.rowDaily.isVisible = !isSoda
        binding.llDailyPlaylists.isVisible = !isSoda
        // 收藏歌手只有网易云有，整行（标题 + 查看全部）一起隐藏
        binding.rowArtists.visibility = if (isNetease) View.VISIBLE else View.GONE
        // 汽水当前提供账号歌单；不展示无法可靠读取的喜欢 / 专辑区，避免空壳卡片。
        binding.rowLiked.isVisible = !isSoda
        binding.llLiked.isVisible = !isSoda
        binding.rowAlbums.isVisible = !isSoda
        binding.llAlbums.isVisible = !isSoda
        binding.tvAlbumsState.isVisible = !isSoda

        if (!logged) {
            clearLists()
            return
        }

        binding.tvNickname.text = nickname().ifBlank { platformName() + "用户" }
        binding.tvPlatformState.text = platformName() + "账号已登录"
        Glide.with(this)
            .load(avatar())
            .transform(CircleCrop())
            .placeholder(R.mipmap.ic_launcher)
            .into(binding.imgAvatar)
        loadData()
    }

    /**
     * 按「云端管理」页保存的顺序重排芯片：只把已启用的平台放入容器，
     * 顺序没变化时不动视图，避免每次 onResume 都重建。
     */
    private fun orderChips(platforms: Set<String>) {
        val container = binding.togglePlatform
        val chips = linkedMapOf(
            SPConfig.CLOUD_NETEASE to binding.itemPlatformNetease,
            SPConfig.CLOUD_QQ to binding.itemPlatformQq,
            SPConfig.CLOUD_KUGOU to binding.itemPlatformKugou,
            SPConfig.CLOUD_SODA to binding.itemPlatformSoda,
        )
        val ordered = platforms.mapNotNull { chips[it] }
        val current = (0 until container.childCount).map { container.getChildAt(it) }
        if (current == ordered) {
            return
        }
        container.removeAllViews()
        ordered.forEach { chip ->
            (chip.parent as? android.view.ViewGroup)?.removeView(chip)
            chip.visibility = View.VISIBLE
            chip.layoutParams = android.widget.LinearLayout.LayoutParams(
                0,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                1f
            )
            container.addView(chip)
        }
    }

    /** 官方图标始终保留，仅用轻量底板与字重表示当前平台。 */
    private fun styleChip(
        view: View,
        label: android.widget.TextView,
        source: String,
    ) {
        val selected = platform == source
        if (selected) {
            view.setBackgroundResource(R.drawable.bg_glass_menu_selected)
        } else {
            view.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        val attr = if (selected) {
            com.google.android.material.R.attr.colorOnSurface
        } else {
            com.google.android.material.R.attr.colorOnSurfaceVariant
        }
        val color = com.google.android.material.color.MaterialColors.getColor(view, attr)
        label.setTextColor(color)
        label.setTypeface(
            null,
            if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )
    }

    private fun platformIcon(source: String): Int = when (source) {
        PlatformLoginActivity.PLATFORM_QQ -> R.drawable.platform_qq
        PlatformLoginActivity.PLATFORM_KUGOU -> R.drawable.platform_kugou
        PlatformLoginActivity.PLATFORM_SODA -> R.drawable.platform_soda
        else -> R.drawable.platform_netease
    }

    private fun platformFullName(source: String = platform): String = when (source) {
        PlatformLoginActivity.PLATFORM_QQ -> "QQ音乐"
        PlatformLoginActivity.PLATFORM_KUGOU -> "酷狗概念版"
        PlatformLoginActivity.PLATFORM_SODA -> "汽水音乐"
        else -> "网易云音乐"
    }

    /** 平台主题色：网易云红、QQ 音乐绿、酷狗蓝 */
    private fun brandColor(source: String): Int = when (source) {
        PlatformLoginActivity.PLATFORM_QQ -> 0xFF31C27C.toInt()
        PlatformLoginActivity.PLATFORM_KUGOU -> 0xFF00A0E9.toInt()
        PlatformLoginActivity.PLATFORM_SODA -> 0xFF111111.toInt()
        else -> 0xFFC20C0C.toInt()
    }

    /** 登录按钮：轻品牌色底与细描边，降低大面积高饱和色的视觉重量。 */
    private fun loginButtonBackground(color: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 15f * resources.displayMetrics.density
            setColor(blendColor(color, android.graphics.Color.WHITE, 0.89f))
            setStroke(1.dp, blendColor(color, android.graphics.Color.WHITE, 0.52f))
        }

    private fun blendColor(base: Int, target: Int, ratio: Float): Int {
        fun channel(shift: Int): Int {
            val from = (base shr shift) and 0xFF
            val to = (target shr shift) and 0xFF
            return (from + (to - from) * ratio).toInt().coerceIn(0, 255)
        }
        return android.graphics.Color.rgb(channel(16), channel(8), channel(0))
    }

    private fun loadData(force: Boolean = false) {
        val target = platform
        val now = System.currentTimeMillis()

        val isNeteaseTarget = target == PlatformLoginActivity.PLATFORM_NETEASE
        val isSodaTarget = target == PlatformLoginActivity.PLATFORM_SODA

        // 先渲染缓存，进入云端页立即有内容。
        // 注意：视图重建（切底栏再回来）后会清空 bound* 并移除所有子 View，
        // 所以这里必须放在「60 秒内直接返回」之前，否则页面会空白到缓存过期。
        if (!isSodaTarget) {
            CloudDataCache.get<MusicModel>(CloudDataCache.likedKey(target))
                ?.let { bindLiked(it.take(5)) }
        }
        CloudDataCache.get<PlayListModel>(CloudDataCache.playlistsKey(target))
            ?.let { bindPlaylists(it.take(6)) }
        CloudDataCache.get<ArtistModel>(CloudDataCache.artistsKey(target))
            ?.let { bindArtists(it.take(6)) }
        CloudDataCache.get<PlayListModel>(CloudDataCache.DAILY_KEY)
            ?.let { bindDaily(it.take(10)) }
        if (!isSodaTarget) loadAlbums(force)

        // 同一平台刚加载过且未过期：缓存已经铺好，无需再请求
        if (!force && target == loadedPlatform && now - loadedAt < DATA_TTL_MS) {
            return
        }
        // 同一平台已有请求在跑就不重复发；换平台时取消上一个请求
        if (target == loadPlatform && loadJob?.isActive == true) {
            return
        }
        loadJob?.cancel()
        loadPlatform = target

        val likedKey = CloudDataCache.likedKey(target)
        val playlistsKey = CloudDataCache.playlistsKey(target)
        val artistsKey = CloudDataCache.artistsKey(target)
        val allFresh = (isSodaTarget || CloudDataCache.isFresh(likedKey)) &&
            CloudDataCache.isFresh(playlistsKey) &&
            (!isNeteaseTarget || CloudDataCache.isFresh(artistsKey))
        if (!force && allFresh) {
            loadedPlatform = target
            loadedAt = System.currentTimeMillis()
            return
        }

        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                // 统一走 CloudRepository：与启动页预取 / 查看全部共享同一份请求，
                // 同一数据不会并发拉两遍
                val liked = if (isSodaTarget) {
                    async { emptyList<MusicModel>() }
                } else {
                    async { CloudRepository.liked(target) }
                }
                val playlists = async { CloudRepository.playlists(target) }
                val daily = if (isSodaTarget) {
                    async { emptyList<PlayListModel>() }
                } else {
                    async { CloudRepository.daily() }
                }
                val artists = if (isNeteaseTarget) {
                    async { CloudRepository.artists(target) }
                } else {
                    null
                }

                val dailyData = awaitOrNull(daily)
                val likedData = awaitOrNull(liked)
                val playlistsData = awaitOrNull(playlists)
                val artistsData = artists?.let { awaitOrNull(it) }

                // 请求期间用户切了平台则丢弃旧结果（正常情况下 Job 已被取消）
                if (platform != target) {
                    return@launch
                }

                // 单项失败或返回空列表时保留缓存里已有的内容，不再清空。
                // 网易云私有接口偶发 301/空数据，直接覆盖会让「我喜欢的音乐」「收藏的歌手」变空白。
                dailyData?.takeIf { it.isNotEmpty() }?.let { bindDaily(it.take(10)) }
                likedData?.takeIf { it.isNotEmpty() }?.let { bindLiked(it.take(5)) }
                playlistsData?.takeIf { it.isNotEmpty() }?.let { bindPlaylists(it.take(6)) }
                artistsData?.takeIf { it.isNotEmpty() }?.let { bindArtists(it.take(6)) }

                loadedPlatform = target
                loadedAt = System.currentTimeMillis()
                if (likedData == null && playlistsData == null) {
                    toast("加载云端数据失败")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            }
        }
    }

    /** await 单项数据：失败返回 null，不影响其它块继续展示 */
    private suspend fun <T> awaitOrNull(deferred: Deferred<T>): T? = try {
        deferred.await()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun invalidateData() {
        loadedPlatform = null
        loadedAt = 0L
    }

    private fun openAll(type: String) {
        navController.navigate(
            R.id.cloudAllFragment,
            bundleOf("type" to type, "platform" to platform)
        )
    }

    private fun logout() {
        when (platform) {
            PlatformLoginActivity.PLATFORM_QQ -> SPConfig.clearQqLogin()
            PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.clearKugouLogin()
            PlatformLoginActivity.PLATFORM_SODA -> SPConfig.clearSodaLogin()
            else -> SPConfig.clearNeteaseLogin()
        }
        // 清掉 WebView 登录态，否则下次点登录会直接回到原账号
        val cookieManager = android.webkit.CookieManager.getInstance()
        cookieManager.removeAllCookies(null)
        cookieManager.flush()
        android.webkit.WebStorage.getInstance().deleteAllData()

        loadJob?.cancel()
        invalidateData()
        CloudRepository.clearPlatform(platform)
        clearLists()
        refreshUi()
        toast("已退出" + platformName() + "账号")
    }

    private fun platformName(p: String = platform): String = when (p) {
        PlatformLoginActivity.PLATFORM_QQ -> "QQ音乐"
        PlatformLoginActivity.PLATFORM_KUGOU -> "酷狗"
        PlatformLoginActivity.PLATFORM_SODA -> "汽水"
        else -> "网易云"
    }

    private fun isLogged(p: String): Boolean = when (p) {
        PlatformLoginActivity.PLATFORM_QQ -> SPConfig.isQqLoggedIn()
        PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.isKugouLoggedIn()
        PlatformLoginActivity.PLATFORM_SODA -> SPConfig.isSodaLoggedIn()
        else -> SPConfig.isNeteaseLoggedIn()
    }

    private fun nickname(): String = when (platform) {
        PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqNickname()
        PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouNickname()
        PlatformLoginActivity.PLATFORM_SODA -> SPConfig.sodaNickname()
        else -> SPConfig.neteaseNickname()
    }

    private fun avatar(): String = when (platform) {
        PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqAvatar()
        PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouAvatar()
        PlatformLoginActivity.PLATFORM_SODA -> SPConfig.sodaAvatar()
        else -> SPConfig.neteaseAvatar()
    }

    /** 登录弹窗：扫码、手机号、网页或 Cookie。 */
    private fun showLoginDialog() {
        // 只允许一个登录弹窗，避免连点叠出多个二维码轮询
        if (loginDialog?.isShowing == true) {
            return
        }
        // 弹窗打开期间锁定平台，防止切平台后把 Cookie 存到别的账号上
        val target = platform

        val view = com.qymusic.app.databinding.DialogLoginBinding.inflate(layoutInflater)
        val dialog = android.app.Dialog(requireContext())
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(view.root)
        dialog.window?.apply {
            setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            // 底部弹出：圆角由布局背景负责，宽度铺满屏幕
            setGravity(android.view.Gravity.BOTTOM)
            setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setDimAmount(0.45f)
        }

        view.tvLoginTitle.text = "登录" + platformName(target)
        val isSoda = target == PlatformLoginActivity.PLATFORM_SODA
        view.btnMethodWeb.isVisible = !isSoda
        view.btnMethodPhone.isVisible = isSoda

        view.toggleLoginMethod.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) {
                return@addOnButtonCheckedListener
            }
            view.groupQr.visibility = if (checkedId == R.id.btn_method_qr) View.VISIBLE else View.GONE
            view.groupWeb.visibility = if (checkedId == R.id.btn_method_web) View.VISIBLE else View.GONE
            view.groupPhone.visibility =
                if (checkedId == R.id.btn_method_phone) View.VISIBLE else View.GONE
            view.groupCookie.visibility = if (checkedId == R.id.btn_method_cookie) View.VISIBLE else View.GONE
            if (checkedId == R.id.btn_method_qr) {
                loadQr(view, dialog, target)
            } else {
                qrJob?.cancel()
            }
        }
        view.toggleLoginMethod.check(R.id.btn_method_qr)

        view.btnQrRefresh.setOnClickListener { loadQr(view, dialog, target) }
        view.btnOpenWeb.setOnClickListener {
            dialog.dismiss()
            loginLauncher.launch(
                Intent(requireContext(), PlatformLoginActivity::class.java)
                    .putExtra(PlatformLoginActivity.EXTRA_PLATFORM, target)
            )
        }
        view.btnSaveCookie.setOnClickListener {
            val cookie = view.etCookie.text.toString().trim()
            if (cookie.isBlank()) {
                toast("Cookie 不能为空")
                return@setOnClickListener
            }
            view.btnSaveCookie.isEnabled = false
            view.btnSaveCookie.text = "正在验证…"
            saveManualCookie(target, cookie) { ok ->
                view.btnSaveCookie.isEnabled = true
                view.btnSaveCookie.text = "保存 Cookie"
                if (ok) {
                    dialog.dismiss()
                }
            }
        }
        view.btnSendSms.setOnClickListener { sendSodaSmsCode(view, dialog) }
        view.btnSmsLogin.setOnClickListener { loginSodaSms(view, dialog, target) }
        view.btnLoginCancel.setOnClickListener { dialog.dismiss() }

        loginDialog = dialog
        dialog.setOnDismissListener {
            qrJob?.cancel()
            qrJob = null
            smsCountdownJob?.cancel()
            smsCountdownJob = null
            SodaApi.clearSmsLoginSession()
            if (loginDialog === dialog) {
                loginDialog = null
            }
        }
        dialog.show()
        // 分组默认已选中「扫码」，check() 不会触发监听器，这里显式加载一次。
        loadQr(view, dialog, target)
    }

    private fun sendSodaSmsCode(
        view: com.qymusic.app.databinding.DialogLoginBinding,
        dialog: android.app.Dialog,
    ) {
        val phone = view.etPhone.text.toString().filter(Char::isDigit).takeLast(11)
        if (!SodaApi.isChineseMobile(phone)) {
            view.tvSmsStatus.text = "请输入正确的手机号"
            return
        }
        view.btnSendSms.isEnabled = false
        view.btnSendSms.text = "发送中…"
        view.tvSmsStatus.text = ""
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = SodaApi.sendSmsLoginCode(phone)
                if (!dialog.isShowing) return@launch
                view.tvSmsStatus.text = result.message.ifBlank { "验证码已发送" }
                smsCountdownJob?.cancel()
                smsCountdownJob = viewLifecycleOwner.lifecycleScope.launch {
                    for (remaining in 60 downTo 1) {
                        if (!dialog.isShowing) break
                        view.btnSendSms.text = "重新获取 ${remaining}s"
                        kotlinx.coroutines.delay(1000)
                    }
                    if (dialog.isShowing) {
                        view.btnSendSms.isEnabled = true
                        view.btnSendSms.text = "获取验证码"
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!dialog.isShowing) return@launch
                view.btnSendSms.isEnabled = true
                view.btnSendSms.text = "获取验证码"
                view.tvSmsStatus.text = e.message?.takeIf { it.isNotBlank() } ?: "验证码发送失败"
            }
        }
    }

    private fun loginSodaSms(
        view: com.qymusic.app.databinding.DialogLoginBinding,
        dialog: android.app.Dialog,
        target: String,
    ) {
        val phone = view.etPhone.text.toString().filter(Char::isDigit).takeLast(11)
        val code = view.etSmsCode.text.toString().trim()
        if (!SodaApi.isChineseMobile(phone)) {
            view.tvSmsStatus.text = "请输入正确的手机号"
            return
        }
        if (!code.matches(Regex("""^\d{4}$"""))) {
            view.tvSmsStatus.text = "请输入 4 位验证码"
            return
        }
        view.btnSmsLogin.isEnabled = false
        view.btnSmsLogin.text = "正在登录…"
        view.tvSmsStatus.text = ""
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = SodaApi.loginWithSms(phone, code)
                saveManualCookie(target, result.cookie) { ok ->
                    if (ok) {
                        dialog.dismiss()
                    } else {
                        view.btnSmsLogin.isEnabled = true
                        view.btnSmsLogin.text = "登录"
                        view.tvSmsStatus.text = "登录信息验证失败"
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!dialog.isShowing) return@launch
                view.btnSmsLogin.isEnabled = true
                view.btnSmsLogin.text = "登录"
                view.tvSmsStatus.text = e.message?.takeIf { it.isNotBlank() } ?: "登录失败"
            }
        }
    }

    private fun loadQr(
        view: com.qymusic.app.databinding.DialogLoginBinding,
        dialog: android.app.Dialog,
        target: String,
    ) {
        if (target == PlatformLoginActivity.PLATFORM_SODA) {
            loadSodaQr(view, dialog)
            return
        }
        qrJob?.cancel()
        view.imgQr.setImageDrawable(null)
        view.tvQrStatus.text = "正在获取二维码…"
        val isQq = target == PlatformLoginActivity.PLATFORM_QQ
        val isKugou = target == PlatformLoginActivity.PLATFORM_KUGOU
        val deadline = System.currentTimeMillis() + QR_TIMEOUT_MS
        qrJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val createUrl = when {
                    isQq -> Api.QR_QQ
                    isKugou -> Api.QR_KUGOU
                    else -> Api.QR_NETEASE
                }
                // 服务端偶发取不到图时自动重试一次，用户不用手动点刷新
                var created: com.qymusic.app.model.QrCreate? = null
                var qrBitmap: android.graphics.Bitmap? = null
                var lastError: Exception? = null
                for (attempt in 0 until 2) {
                    try {
                        val result = Get<com.qymusic.app.model.QrCreate>(createUrl).await()
                        val bitmap = decodeQr(result.image)
                        if (bitmap != null) {
                            created = result
                            qrBitmap = bitmap
                            break
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                val data = created
                val bitmap = qrBitmap
                if (data == null || bitmap == null) {
                    view.tvQrStatus.text = lastError?.message?.takeIf { it.isNotBlank() }
                        ?: "二维码获取失败，请刷新"
                    return@launch
                }
                view.imgQr.setImageBitmap(bitmap)
                view.tvQrStatus.text = "请使用" + platformName(target) + "扫码"

                val id = if (isQq) data.qrsig else data.key
                if (id.isBlank()) {
                    view.tvQrStatus.text = "二维码信息缺失，请刷新"
                    return@launch
                }
                var failures = 0
                while (true) {
                    if (System.currentTimeMillis() > deadline) {
                        view.tvQrStatus.text = "二维码已超时，请刷新"
                        return@launch
                    }
                    kotlinx.coroutines.delay(2000)
                    val poll = try {
                        Get<com.qymusic.app.model.QrPoll>(
                            when {
                                isQq -> Api.QR_QQ_POLL
                                isKugou -> Api.QR_KUGOU_POLL
                                else -> Api.QR_NETEASE_POLL
                            }
                        ) {
                            addQuery(if (isQq) "qrsig" else "key", id)
                        }.await()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 轮询偶发失败（切网/超时）不直接中断，连续 3 次才提示
                        failures++
                        if (failures >= 3) {
                            view.tvQrStatus.text = "网络异常，请刷新二维码"
                            return@launch
                        }
                        continue
                    }
                    failures = 0
                    when (poll.status) {
                        "success" -> {
                            view.tvQrStatus.text = "登录成功"
                            saveManualCookie(target, poll.cookie) { ok ->
                                if (ok) {
                                    dialog.dismiss()
                                } else {
                                    view.tvQrStatus.text = "登录信息无效，请刷新二维码"
                                }
                            }
                            return@launch
                        }
                        "scanned" -> view.tvQrStatus.text = "已扫码，请在手机上确认"
                        "expired" -> {
                            view.tvQrStatus.text = "二维码已过期，请刷新"
                            return@launch
                        }
                        "failed" -> {
                            view.tvQrStatus.text = "登录已取消"
                            return@launch
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                view.tvQrStatus.text = "二维码获取失败：" + (e.message ?: "网络异常")
            }
        }
    }

    private fun loadSodaQr(
        view: com.qymusic.app.databinding.DialogLoginBinding,
        dialog: android.app.Dialog,
    ) {
        qrJob?.cancel()
        view.imgQr.setImageDrawable(null)
        view.tvQrStatus.text = "正在获取二维码…"
        qrJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val challenge = SodaApi.createLoginChallenge()
                val bitmap = decodeQr(challenge.image)
                if (bitmap == null) {
                    view.tvQrStatus.text = "二维码图片无效，请刷新"
                    return@launch
                }
                view.imgQr.setImageBitmap(bitmap)
                view.tvQrStatus.text = "请使用汽水音乐 App 扫码"
                var failures = 0
                while (true) {
                    if (System.currentTimeMillis() > challenge.expiresAt) {
                        view.tvQrStatus.text = "二维码已过期，请刷新"
                        return@launch
                    }
                    kotlinx.coroutines.delay(2000)
                    val result = try {
                        SodaApi.pollLogin(challenge.token)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failures++
                        if (failures >= 3) {
                            view.tvQrStatus.text = "网络异常，请刷新二维码"
                            return@launch
                        }
                        continue
                    }
                    failures = 0
                    when (result.status) {
                        "success" -> {
                            view.tvQrStatus.text = "登录成功"
                            saveManualCookie(PlatformLoginActivity.PLATFORM_SODA, result.cookie) { ok ->
                                if (ok) dialog.dismiss()
                                else view.tvQrStatus.text = "登录信息无效，请刷新二维码"
                            }
                            return@launch
                        }
                        "scanned" -> view.tvQrStatus.text =
                            result.message.ifBlank { "已扫码，请在手机上确认" }
                        "verify" -> {
                            view.tvQrStatus.text =
                                result.message.ifBlank { "汽水要求短信验证，请改用 Cookie 登录" }
                            return@launch
                        }
                        "expired" -> {
                            view.tvQrStatus.text = "二维码已过期，请刷新"
                            return@launch
                        }
                        "failed" -> {
                            view.tvQrStatus.text =
                                result.message.ifBlank { "登录已取消，请刷新二维码" }
                            return@launch
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                view.tvQrStatus.text =
                    "二维码获取失败：" + (e.message ?: "网络异常")
            }
        }
    }

    private fun decodeQr(base64: String): android.graphics.Bitmap? = try {
        // 兼容 data:image/png;base64, 前缀
        val raw = base64.substringAfter("base64,", base64).trim()
        val bytes = android.util.Base64.decode(raw, android.util.Base64.DEFAULT)
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (e: Exception) {
        null
    }

    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
        menuInflater.inflate(R.menu.menu_cloud, menu)
    }

    override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
        when (menuItem.itemId) {
            R.id.search -> {
                navigateToDestination(R.id.searchMusicFragment)
                return true
            }

            R.id.sleep_timer -> {
                SleepTimerDialog.show(requireContext())
                return true
            }

            R.id.play_queue -> {
                showPlayQueue()
                return true
            }

            R.id.settings_cloud -> {
                navigateToDestination(R.id.settingFragment)
                return true
            }
        }
        return false
    }

    /** 播放队列：直接展示已有的 PlayQueueDialogFragment，不重复实现队列页 */
    private fun showPlayQueue() {
        val fragmentManager = requireActivity().supportFragmentManager
        if (fragmentManager.findFragmentByTag(PLAY_QUEUE_TAG) != null) {
            return
        }
        com.qymusic.app.ui.fragment.play.PlayQueueDialogFragment()
            .show(fragmentManager, PLAY_QUEUE_TAG)
    }

    /**
     * 用 Cookie 换账号信息并保存；扫码与手动 Cookie 共用。
     * 成功后会失效缓存并刷新界面。
     */
    private fun saveManualCookie(
        target: String,
        cookie: String,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (!isAdded) {
            onResult(false)
            return
        }
        val api = when (target) {
            PlatformLoginActivity.PLATFORM_QQ -> Api.QQ_ACCOUNT
            PlatformLoginActivity.PLATFORM_KUGOU -> Api.KUGOU_ACCOUNT
            else -> Api.NETEASE_ACCOUNT
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // 账号信息接口偶发失败（QQ 资料接口/酷狗网关风控）时，只要 Cookie 里有 uid
                // 也先把登录态保存下来，避免“刚登录就提示过期”，播放/歌单仍可继续用
                val account = if (target == PlatformLoginActivity.PLATFORM_SODA) {
                    if (!SodaApi.hasLoginCookie(cookie)) {
                        toast("Cookie 中缺少汽水登录态")
                        onResult(false)
                        return@launch
                    }
                    try {
                        SodaApi.fetchAccount(cookie)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast(e.message?.takeIf { it.isNotBlank() } ?: "汽水登录状态验证失败")
                        onResult(false)
                        return@launch
                    }
                } else {
                    try {
                        Get<com.qymusic.app.model.PlatformAccount>(api) {
                            addQuery("cookie", cookie)
                        }.await()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }

                if (account != null) {
                    when (target) {
                        PlatformLoginActivity.PLATFORM_QQ -> SPConfig.saveQqLogin(
                            cookie, account.userId.toString(), account.nickname, account.avatarUrl
                        )
                        PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.saveKugouLogin(
                            cookie, account.userId, account.nickname, account.avatarUrl
                        )
                        PlatformLoginActivity.PLATFORM_SODA -> SPConfig.saveSodaLogin(
                            cookie, account.userId, account.nickname, account.avatarUrl
                        )
                        else -> SPConfig.saveNeteaseLogin(
                            cookie, account.userId, account.nickname, account.avatarUrl
                        )
                    }
                } else {
                    val uid = uidFromCookie(target, cookie)
                    if (uid <= 0L) {
                        toast("Cookie 无效或已过期")
                        onResult(false)
                        return@launch
                    }
                    when (target) {
                        PlatformLoginActivity.PLATFORM_QQ -> SPConfig.saveQqLogin(
                            cookie, uid.toString(), "QQ用户", ""
                        )
                        PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.saveKugouLogin(
                            cookie, uid, "酷狗用户", ""
                        )
                        PlatformLoginActivity.PLATFORM_SODA -> {
                            toast("汽水登录状态验证失败")
                            onResult(false)
                            return@launch
                        }
                        else -> {
                            toast("Cookie 无效或已过期")
                            onResult(false)
                            return@launch
                        }
                    }
                }

                // 换账号后旧缓存可能属于其它账号，先清掉
                CloudRepository.clearPlatform(target)
                invalidateData()
                // 登录的是当前选中的平台才立刻刷新，否则等切过去再加载
                if (platform == target) {
                    refreshUi()
                }
                toast("登录成功" + if (account?.nickname.isNullOrBlank()) "" else "：" + account.nickname)
                onResult(true)
                askSwitchCatalog(target)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Cookie 无效或已过期")
                onResult(false)
            }
        }
    }

    /** 从 Cookie 中兜底解析 uid（QQ 的 uin/musicid、酷狗的 userid/KugooID） */
    private fun uidFromCookie(target: String, cookie: String): Long {
        val keys = when (target) {
            PlatformLoginActivity.PLATFORM_QQ -> listOf("uin", "musicid")
            PlatformLoginActivity.PLATFORM_KUGOU -> listOf("userid", "KugooID")
            else -> listOf("userId", "userid")
        }
        for (part in cookie.split(";")) {
            val kv = part.trim().split("=", limit = 2)
            if (kv.size != 2) {
                continue
            }
            if (keys.none { it.equals(kv[0].trim(), ignoreCase = true) }) {
                continue
            }
            val digits = kv[1].filter { it.isDigit() }
            val uid = digits.toLongOrNull() ?: 0L
            if (uid > 0L) {
                return uid
            }
        }
        return 0L
    }

    // ------------------------------------------------------------------ 酷狗签到领 VIP

    /** 副标题：优先展示上次查询到的会员 / 签到状态，Cookie 变化后回到默认文案 */
    private fun kugouVipStateText(): String {
        val cookie = SPConfig.kugouCookie()
        val cached = kugouVipStatusText
        return if (cookie.isNotBlank() && cookie == kugouVipStatusCookie && !cached.isNullOrBlank()) {
            cached
        } else {
            KUGOU_VIP_HINT
        }
    }

    /** 进入云端页时静默刷新一次签到状态（60 秒内不重复请求，失败保留默认文案） */
    private fun refreshKugouVipStatus() {
        val cookie = SPConfig.kugouCookie()
        if (cookie.isBlank()) {
            return
        }
        val now = System.currentTimeMillis()
        if (cookie == kugouVipStatusCookie && now - kugouVipStatusAt < DATA_TTL_MS) {
            return
        }
        if (kugouVipStatusJob?.isActive == true) {
            return
        }
        kugouVipStatusJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val raw = Get<String>(Api.KUGOU_VIP_STATUS) {
                    addQuery("cookie", cookie)
                }.await().orEmpty()
                if (vipError(raw) != null) {
                    return@launch
                }
                val summary = vipSummary(raw).replace("\n", " · ").take(120)
                if (summary.isBlank()) {
                    return@launch
                }
                kugouVipStatusText = summary
                kugouVipStatusCookie = cookie
                kugouVipStatusAt = System.currentTimeMillis()
                if (isAdded && binding.cardKugouVip.isVisible) {
                    binding.tvKugouVipState.text = summary
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 静默失败：接口异常时保留默认文案，点击签到时再给出明确提示
            }
        }
    }

    /**
     * 签到入口：先查 /kg/vip/status，再弹确认框；确认后调用 /kg/vip/checkin。
     * 服务端返回结构可能随酷狗侧调整，这里沿用宽松解析，未知字段直接展示原始数据。
     */
    private fun checkKugouVip() {
        if (!isAdded || platform != PlatformLoginActivity.PLATFORM_KUGOU) {
            return
        }
        val cookie = SPConfig.kugouCookie()
        if (cookie.isBlank() || !SPConfig.isKugouLoggedIn()) {
            showKugouVipDialog("登录已失效", "酷狗登录信息已失效，请重新登录酷狗概念版账号后再签到。")
            return
        }
        val button = binding.btnKugouCheckin
        if (!button.isEnabled) {
            return
        }
        button.isEnabled = false
        button.text = "查询中…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val raw = Get<String>(Api.KUGOU_VIP_STATUS) {
                    addQuery("cookie", cookie)
                }.await().orEmpty()
                val error = vipError(raw)
                if (error != null) {
                    showKugouVipDialog("查询失败", error)
                    return@launch
                }
                val summary = vipSummary(raw)
                if (summary.isNotBlank()) {
                    val compact = summary.replace("\n", " · ").take(120)
                    kugouVipStatusText = compact
                    kugouVipStatusCookie = cookie
                    kugouVipStatusAt = System.currentTimeMillis()
                    if (binding.cardKugouVip.isVisible) {
                        binding.tvKugouVipState.text = compact
                    }
                }
                if (!isAdded) {
                    return@launch
                }
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("酷狗签到领 VIP")
                    .setMessage(summary.ifBlank { "点击「立即签到」领取今日 VIP 权益。" })
                    .setNegativeButton("取消", null)
                    .setPositiveButton("立即签到") { _, _ -> submitKugouCheckin(cookie) }
                    .show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                showKugouVipDialog("登录已失效", "酷狗 Cookie 已失效，请重新登录酷狗账号后再签到。")
            } finally {
                resetKugouCheckinButton()
            }
        }
    }

    private fun submitKugouCheckin(cookie: String) {
        if (!isAdded) {
            return
        }
        binding.btnKugouCheckin.isEnabled = false
        binding.btnKugouCheckin.text = "签到中…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val raw = Get<String>(Api.KUGOU_VIP_CHECKIN) {
                    addQuery("cookie", cookie)
                }.await().orEmpty()
                val error = vipError(raw)
                if (error != null) {
                    showKugouVipDialog("签到失败", error)
                    return@launch
                }
                val summary = vipSummary(raw)
                if (summary.isNotBlank() && binding.cardKugouVip.isVisible) {
                    binding.tvKugouVipState.text = summary.replace("\n", " · ").take(120)
                }
                showKugouVipDialog(
                    "签到成功",
                    summary.ifBlank { "今日签到完成，VIP 权益已到账。" }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                showKugouVipDialog("登录已失效", "酷狗 Cookie 已失效，请重新登录酷狗账号后再签到。")
            } finally {
                resetKugouCheckinButton()
            }
        }
    }

    private fun resetKugouCheckinButton() {
        if (!isAdded) {
            return
        }
        binding.btnKugouCheckin.isEnabled = true
        binding.btnKugouCheckin.text = "立即签到"
    }

    private fun showKugouVipDialog(title: String, message: String) {
        if (!isAdded) {
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(message.ifBlank { "暂无数据" })
            .setPositiveButton("知道了", null)
            .show()
    }

    /** 服务端 code 非成功时返回提示文案，成功（或没有 code 字段）返回 null */
    private fun vipError(raw: String): String? {
        val json = runCatching { org.json.JSONObject(raw.trim()) }.getOrNull() ?: return null
        if (!json.has("code")) {
            return null
        }
        val code = json.optInt("code", 0)
        if (code == 200 || code == 0) {
            return null
        }
        return json.optString("msg")
            .ifBlank { json.optString("message") }
            .ifBlank { "Cookie 已失效或未登录，请重新登录酷狗。" }
    }

    /**
     * 把 VIP 状态 / 签到结果整理成可读文本。
     * 字段名不固定，逐个尝试常见命名，全部落空时直接展示原始数据。
     */
    private fun vipSummary(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) {
            return ""
        }
        val json = runCatching { org.json.JSONObject(text) }.getOrNull()
            ?: return text.take(300)
        val rawData = json.opt("data")
        if (rawData is String && rawData.isNotBlank()) {
            return rawData.take(300)
        }
        val data = rawData as? org.json.JSONObject ?: json

        fun field(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
            if (!data.has(key)) {
                return@firstNotNullOfOrNull null
            }
            val value = data.opt(key) ?: return@firstNotNullOfOrNull null
            val valueText = if (value is Boolean) {
                if (value) "是" else "否"
            } else {
                value.toString()
            }
            valueText.takeIf { it.isNotBlank() && it != "null" }
        }

        val lines = mutableListOf<String>()
        field("nickname", "nickName", "userName", "nick", "user")?.let { lines += "账号：$it" }
        field(
            "isVip", "vip", "isMember", "vipStatus", "member", "vipType", "status", "state"
        )?.let { lines += "会员状态：$it" }
        field(
            "vipExpire", "vipExpireTime", "expireTime", "vipEndTime", "endTime",
            "expireAt", "vipEndDate", "expireDate"
        )?.let { lines += "到期时间：$it" }
        field(
            "isSign", "todaySign", "todaySignIn", "signed", "signStatus",
            "checkin", "checkinStatus", "isCheckin"
        )?.let { lines += "签到状态：$it" }
        field(
            "reward", "rewardDesc", "rewardName", "vipDays", "days",
            "giftName", "gift", "score", "points", "coin"
        )?.let { lines += "本次奖励：$it" }
        field("msg", "message", "tips", "desc")?.let { lines += it }

        return if (lines.isEmpty()) data.toString().take(300) else lines.joinToString("\n")
    }
}

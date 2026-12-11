package com.qymusic.app.ui.activity

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ComponentName
import android.content.DialogInterface
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import com.drake.engine.adapter.FragmentAdapter
import com.drake.engine.base.EngineActivity
import com.drake.engine.utils.AppUtils
import com.drake.engine.utils.dp
import com.drake.net.Get
import com.drake.net.component.Progress
import com.drake.net.interfaces.ProgressListener
import com.drake.net.utils.scope
import com.drake.net.utils.scopeNet
import com.drake.tooltip.toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayoutMediator
import com.hjq.permissions.Permission
import com.hjq.permissions.XXPermissions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.qymusic.app.R
import com.qymusic.app.config.SPConfig
import com.qymusic.app.config.shouldShowPlayerBar
import com.qymusic.app.databinding.ActivityMainBinding
import com.qymusic.app.databinding.DialogTermsBinding
import com.qymusic.app.download.DownloadService
import com.qymusic.app.model.UpdateModel
import com.qymusic.app.ui.fragment.play.LyricsFragment
import com.qymusic.app.ui.fragment.play.MusicPlayFragment
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.common.MediaItem
import com.google.common.util.concurrent.MoreExecutors
import com.qymusic.app.service.MusicService
import com.qymusic.app.sync.SyncRemoteInfo
import com.qymusic.app.sync.SyncRepository
import com.qymusic.app.sync.SyncSnapshot
import com.qymusic.app.sync.SyncUi
import com.qymusic.app.utils.getMusicInfo
import com.qymusic.app.utils.AppUpdater
import com.qymusic.app.utils.KeepAliveUtils
import com.qymusic.app.utils.UiStateStore
import com.qymusic.app.utils.fixNestedScroll
import com.qymusic.app.utils.json
import com.qymusic.app.utils.startPlayback
import com.qymusic.app.widget.CompactBottomNav
import java.io.File

class MainActivity : EngineActivity<ActivityMainBinding>(R.layout.activity_main), Player.Listener {

  private companion object {
    const val ACTION_SHOW_LYRICS = "ACTION_SHOW_LYRICS"
  }

  private val mainViewModel by viewModels<MainViewModel>()

  private lateinit var bottomBarBehavior: BottomSheetBehavior<FrameLayout>

  private lateinit var windowInsetsController: WindowInsetsControllerCompat

  /**
   * 是否是亮色状态栏
   */
  private var isLightStatusBar = true

  private val bottomBarHeight = 68.dp

  /** 迷你播放栏实际高度（布局完成后测量，避免被底部导航裁切） */
  private var playerBarHeight = 72.dp

  /** 底部导航栏内容区固定高度（首页 / 云端），系统安全区另外叠加 */
  private val bottomNavHeight = 56.dp

  private var navigationBarInset = 0

  /** 底部播放栏当前是否可见（没有开始播放歌曲时隐藏） */
  private var bottomBarVisible = false

  /** applyBottomMetrics 去重缓存，避免每次切换页面都重复改布局参数 */
  /** 正在切换的底栏目标，防止快速连点导致导航失败后卡住 */
  private var pendingTabId = 0

  /** 当前迷你播放栏封面地址，切歌 / 收藏状态变化时避免重复加载同一张图 */
  private var lastCoverPic: Any? = null

  /** 别的设备在出声时的播放信息；本机出声时为 null */
  private var remoteInfo: SyncRemoteInfo? = null

  private var lastPeekHeight = -1
  private var lastNavReserve = -1
  private var lastNavMargin = -1
  private var lastSheetPadding = -1
  private var lastFillHeight = -1
  private var lastPlayerPadding = -1

  /** 底部导航栏是否显示：只剩一个模块时隐藏整条导航 */
  private var bottomNavVisible = true

  /** 当前页面是否是一级模块（首页/云端），子页面不显示底栏 */
  private var currentIsModule = true

  /** 播放页是否已上滑展开：展开后隐藏底部导航，让封面/歌词占满整屏 */
  private var playerExpanded = false

  var _downloadService: DownloadService? = null

  /** 播放器控制器：Activity 从后台回来时主动同步一次，保证底栏控件不消失 */
  private var appController: MediaController? = null

  private val onBackPressedCallback = object : OnBackPressedCallback(true) {
    override fun handleOnBackPressed() {
      // 只有展开的播放面板才需要先收起；HIDDEN / SETTLING 时不要再吞掉返回键
      if (this@MainActivity::bottomBarBehavior.isInitialized &&
        bottomBarVisible &&
        bottomBarBehavior.state == BottomSheetBehavior.STATE_EXPANDED
      ) {
        mainViewModel.changeBottomBarExpand(false)
        return
      }
      // 还有页面可退就交给 Navigation
      val nav = currentNavController()
      if (nav != null) {
        val graph = runCatching { nav.graph }.getOrNull()
        val graphId = graph?.id
        val currentId = nav.currentDestination?.id
        // 返回栈只剩 nav_graph（页面已残留，例如 FragmentManager 已保存状态时 pop 未移除 Fragment）：
        // 先复位到起始页，否则会卡在设置页且所有跳转都会抛 action not found
        if (graphId != null && currentId == graphId) {
          if (!recoverNavigation()) {
            recreate()
          }
          return
        }
        if (nav.popBackStack()) {
          // pop 后如果只剩 nav_graph，同样立即复位，避免残留页面接管点击
          if (graphId != null && nav.currentDestination?.id == graphId) {
            recoverNavigation()
          }
          // 部分机型上 pop 只更新了返回栈，设置页 Fragment 仍留在屏幕上：
          // 等退出动画结束后检查一次，仍然不一致就重建
          binding.root.postDelayed({ verifySettingsFragment(nav) }, 450)
          return
        }
        // 返回栈已空但当前仍不是起始页：导航状态异常，直接回首页
        if (graph != null && currentId != null && currentId != graph.startDestinationId) {
          if (!navigateToStart(nav)) {
            recreate()
          }
          return
        }
      }
      // 已经在首页根页面：回到后台而不是销毁界面。
      // 这样从桌面点回来能直接恢复原页面，不会重新走启动页；后台播放也不会中断。
      moveTaskToBack(true)
    }
  }

  /** 按需查找 NavController：init() 早于 onCreate 里的局部引用，不能只存一次 */
  private fun currentNavController(): NavController? = runCatching {
    (supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment)
      ?.navController
  }.getOrNull()

  /**
   * 返回栈损坏（当前目的地是 nav_graph，页面上却还残留着上一个 Fragment）时复位到起始页。
   *
   * 出现原因：FragmentManager 已保存状态时 Navigation popBackStack 只更新了返回栈、
   * 没有真正移除 Fragment，于是设置页仍显示但 currentDestination 变成 nav_graph，
   * 之后点任何一项都会抛 action not found，返回键也无法退出。
   */
  fun recoverNavigation(): Boolean {
    val nav = currentNavController() ?: return false
    val graph = runCatching { nav.graph }.getOrNull() ?: return false
    if (nav.currentDestination?.id != graph.id) {
      return false
    }
    return navigateToStart(nav)
  }

  /** 清空返回栈并回到导航图起始页（首页）。 */
  private fun navigateToStart(nav: NavController): Boolean {
    val graph = runCatching { nav.graph }.getOrNull() ?: return false
    return runCatching {
      val options = androidx.navigation.NavOptions.Builder()
        .setPopUpTo(graph.id, true)
        .setLaunchSingleTop(true)
        .build()
      nav.navigate(graph.startDestinationId, null, options)
      UiStateStore.lastNavDestination = graph.startDestinationId
      true
    }.getOrDefault(false)
  }

  /**
   * pop 之后的兜底检查：设置页 Fragment 是否真的从屏幕上移除了。
   *
   * <p>极少数机型在 FragmentManager 已保存状态时，popBackStack 只更新了返回栈，
   * Fragment 事务没有执行，于是页面还停在设置页、返回栈却认为已经回到首页。
   * 等退出动画结束后再比对一次，发现不一致就重建 Activity。</p>
   */
  private fun verifySettingsFragment(nav: NavController) {
    if (isFinishing || isDestroyed) {
      return
    }
    val host = supportFragmentManager.findFragmentById(R.id.nav_host_fragment)
      as? NavHostFragment ?: return
    val visible = host.childFragmentManager.fragments.lastOrNull {
      it.isVisible && !it.isRemoving &&
        it.javaClass.name.startsWith("com.qymusic.app.ui.fragment.setting.")
    } ?: return
    val destination = nav.currentDestination
      as? androidx.navigation.fragment.FragmentNavigator.Destination ?: return
    if (destination.className != visible.javaClass.name) {
      recreate()
    }
  }

  private var serviceBound = false

  private val serviceConnection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
      val binder = service as DownloadService.DownloadBinder
      _downloadService = binder.getService()
      serviceBound = true
    }

    override fun onServiceDisconnected(name: ComponentName?) {
      serviceBound = false
      _downloadService = null
    }
  }

  override fun init() {
    super.init()
    onBackPressedDispatcher.addCallback(this, onBackPressedCallback)

    bindService(Intent(this, DownloadService::class.java), serviceConnection, BIND_AUTO_CREATE)

    // 首次启动必须先同意用户协议与隐私政策，否则直接退出
    if (!SPConfig.isTermsAgreed()) {
      showTermsDialog()
      return
    }

    requestRuntimePermissions()
    promptKeepAlive()
    scheduleUpdateCheck()
  }

  /**
   * 用户协议与隐私政策弹窗（首次启动展示，不同意直接退出进程）
   */
  private fun showTermsDialog() {
    val view = DialogTermsBinding.inflate(layoutInflater)
    // 协议正文是 HTML，交给 HtmlCompat 渲染：保留标题加粗与段落换行
    view.tvTerms.text = androidx.core.text.HtmlCompat.fromHtml(
      getString(R.string.terms_content),
      androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY
    )
    val dialog = Dialog(this)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    dialog.setContentView(view.root)
    dialog.setCancelable(false)
    dialog.setCanceledOnTouchOutside(false)
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      // 加深遮罩，避免从弹窗圆角外透视到下面的内容
      setDimAmount(0.75f)
      val width = (resources.displayMetrics.widthPixels * 0.92f).toInt()
      setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // 「同意并继续」倒计时 5 秒才可点击，避免未阅读就点同意；
    // 「不同意并退出」保持立即可点。
    var remain = 5
    view.btnAgree.isEnabled = false
    view.btnAgree.text = "同意并继续（${remain}s）"
    lifecycleScope.launch {
      while (remain > 0) {
        delay(1000)
        remain--
        if (remain > 0) {
          view.btnAgree.text = "同意并继续（${remain}s）"
        }
      }
      view.btnAgree.isEnabled = true
      view.btnAgree.text = "同意并继续"
    }

    view.btnAgree.setOnClickListener {
      SPConfig.setTermsAgreed(true)
      dialog.dismiss()
      requestRuntimePermissions()
      scheduleUpdateCheck()
    }
    view.btnDisagree.setOnClickListener {
      dialog.dismiss()
      exitApp()
    }
    dialog.show()
  }

  /** 不同意协议：结束所有界面并杀死进程 */
  private fun exitApp() {
    try {
      finishAffinity()
    } catch (ignored: Exception) {
    }
    android.os.Process.killProcess(android.os.Process.myPid())
    kotlin.system.exitProcess(0)
  }

  private fun requestRuntimePermissions() {
    if (!XXPermissions.isGrantedPermissions(this, Permission.MANAGE_EXTERNAL_STORAGE)) {
      MaterialAlertDialogBuilder(this)
        .setTitle("提示")
        .setMessage("需要存储权限，App才能将下载文件保存到外部储存，如果不授权将保存在Android文件夹内")
        .setPositiveButton("授权") { dialog, which ->
          XXPermissions.with(this).permission(
            Permission.MANAGE_EXTERNAL_STORAGE,
          )
            .request(null)
        }
        .setNegativeButton("取消", null)
        .show()
    }

    if (!XXPermissions.isGrantedPermissions(this, Permission.POST_NOTIFICATIONS)) {
      MaterialAlertDialogBuilder(this)
        .setTitle("展示通知")
        .setMessage(
          "需要通知权限，App 才能显示下载进度和后台播放控制（通知栏 / 锁屏）。\n" +
            "不授权时，后台播放更容易被系统清理。"
        )
        .setPositiveButton("授权") { dialog, which ->
          XXPermissions.with(this).permission(
            Permission.POST_NOTIFICATIONS
          ).request(null)
        }
        .setNegativeButton("取消", null)
        .show()
    }
  }

  /**
   * 后台保活提示：切到后台被系统清理后，重新进入会重新加载页面、播放也会中断。
   *
   * 以前只提示一次，用户点「暂不」后再也不提醒；现在没配置好时每 3 天提醒一次，
   * 配置完成（忽略电池优化 + 通知权限）后不再出现。
   */
  private fun promptKeepAlive() {
    if (KeepAliveUtils.isFullyConfigured(this)) {
      return
    }
    if (!SPConfig.shouldPromptKeepAlive()) {
      return
    }
    SPConfig.markKeepAlivePrompted()
    MaterialAlertDialogBuilder(this)
      .setTitle("保持后台播放")
      .setMessage(
        "系统清理后台后，音乐会被暂停，重新打开 App 也会重新加载。\n\n" +
          "点「一键前往系统设置」，在系统里把省电策略设为「无限制」并允许自启动；" +
          "也可以在设置 → 通用设置 → 后台保活中逐项开启。"
      )
      .setPositiveButton("一键前往系统设置") { _, _ ->
        KeepAliveUtils.openBackgroundSettings(this)
      }
      .setNeutralButton("自启动设置") { _, _ ->
        KeepAliveUtils.openAutoStartSettings(this)
      }
      .setNegativeButton("暂不", null)
      .show()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleLaunchIntent(intent)
  }

  /** 通知栏「歌词」按钮：直接切到歌词页并展开为全屏 */
  private fun handleLaunchIntent(intent: Intent?) {
    if (intent?.action != ACTION_SHOW_LYRICS) {
      return
    }
    intent.action = null
    binding.vpMusic.setCurrentItem(1, false)
    binding.root.postDelayed({
      if (!isFinishing && !isDestroyed) {
        mainViewModel.changeBottomBarExpand(true)
      }
    }, 350)
  }

  /**
   * 进程仍存活时的界面恢复。
   *
   * 系统销毁 Activity 后重建，NavController 只有冷启动分支不会自动回到原页面；
   * 这里只恢复无必填参数的页面，避免歌单详情等页面缺参数时崩溃。
   */
  private fun restoreUiState(
    navController: androidx.navigation.NavController,
    savedInstanceState: Bundle?
  ) {
    if (savedInstanceState != null) {
      return
    }
    val target = UiStateStore.lastNavDestination
    if (target == 0) {
      return
    }
    if (navController.currentDestination?.id == target) {
      return
    }
    val destination = runCatching { navController.graph.findNode(target) }.getOrNull() ?: return
    val hasRequiredArgs = destination.arguments.values.any { !it.isNullable && it.defaultValue == null }
    if (hasRequiredArgs) {
      return
    }
    runCatching {
      // 起始页保留在栈底：恢复设置等子页面后按返回仍能回到首页，
      // 也避免返回栈只剩 nav_graph 导致导航状态损坏
      val options = androidx.navigation.NavOptions.Builder()
        .setPopUpTo(navController.graph.startDestinationId, false)
        .setLaunchSingleTop(true)
        .build()
      navController.navigate(target, null, options)
    }
  }

  private fun scheduleUpdateCheck() {    // 启动后尽快检查更新：服务端下发最低版本时会弹出不可取消的强制更新弹窗
    lifecycleScope.launch {
      delay(600)
      AppUpdater.checkOnStart(this@MainActivity)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (android.os.Build.VERSION.SDK_INT >= 36 && checkSelfPermission("android.permission.POST_PROMOTED_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      requestPermissions(arrayOf("android.permission.POST_PROMOTED_NOTIFICATIONS"), 1002)
    }
    WindowCompat.setDecorFitsSystemWindows(window, false)

    val navHostFragment = supportFragmentManager
      .findFragmentById(R.id.nav_host_fragment) as NavHostFragment

    val navController = navHostFragment.navController

    windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)

    // 页面铺满到系统栏区域，去掉系统导航栏的对比度遮罩/分隔线
    window.statusBarColor = Color.TRANSPARENT
    window.navigationBarColor = Color.TRANSPARENT
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      window.isStatusBarContrastEnforced = false
      window.isNavigationBarContrastEnforced = false
    }
    // 系统栏区域铺同样的 surface 底色，避免底部露出一条异色空白
    runCatching {
      val surface = com.google.android.material.color.MaterialColors.getColor(
        binding.root,
        com.google.android.material.R.attr.colorSurface
      )
      window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(surface))
    }

    navController.addOnDestinationChangedListener { controller, destination, arguments ->
      UiStateStore.lastNavDestination = destination.id
      val showPlayerBar = destination.shouldShowPlayerBar()
      if (!showPlayerBar) {
        mainViewModel.changeBottomBarExpand(false)
      }
      mainViewModel.changeBottomBarVisible(showPlayerBar)
      // 只有一级模块显示底部导航，设置/详情等子页面隐藏
      currentIsModule = com.qymusic.app.config.NavModules.find(destination.id) != null
      syncBottomNavVisibility()
      applyBottomMetrics()
      // 返回到已被隐藏的模块时（例如设置页返回云端），自动切到仍显示的模块
      binding.bottomNav.post { ensureVisibleDestination(controller) }
    }

    // 底部导航：按注册表动态生成（可在设置里隐藏模块）
    rebuildBottomNav(navController)

    // 通用设置里的「默认启动页」：冷启动完成后跳到目标模块
    applyDefaultStartPage(navController, savedInstanceState)
    // 进程仍存活、只是 Activity 被系统销毁时：恢复上次页面，不重新加载
    restoreUiState(navController, savedInstanceState)
    handleLaunchIntent(intent)
    // 播放控制器跟着 Activity 走，不在 onStart/onStop 里反复建/释放：
    // 每次切回前台都重新连接会话，会卡一下，也容易把播放状态同步乱
    connectPlayerController()
  }

  /**
   * 冷启动后按「默认启动页」跳转（设置 → 通用设置）。
   *
   * 只处理从桌面正常启动：savedInstanceState 为空、ACTION_MAIN、无 data、非最近任务恢复，
   * 因此深链、通知、分享进入仍走原有路由，旋转屏幕 / 切换主题引起的重建也不会重复跳转。
   * 跳转时把原起始页一起清出返回栈，避免按返回又回到首页。
   */
  private fun applyDefaultStartPage(
    navController: androidx.navigation.NavController,
    savedInstanceState: Bundle?
  ) {
    if (savedInstanceState != null) {
      return
    }
    val launchIntent = intent ?: return
    if (launchIntent.action != Intent.ACTION_MAIN || launchIntent.data != null) {
      return
    }
    if (launchIntent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) {
      return
    }

    // NavModules.startPage() 会在所选模块被隐藏时回落到第一个可见模块
    val targetId = com.qymusic.app.config.NavModules.startPage().id
    if (navController.currentDestination?.id == targetId) {
      return
    }
    runCatching {
      val options = androidx.navigation.NavOptions.Builder()
        .setPopUpTo(navController.graph.startDestinationId, true)
        .setLaunchSingleTop(true)
        .build()
      navController.navigate(targetId, null, options)
    }
  }

  /**
   * 根据 NavModules 注册表生成底部导航；设置页隐藏模块后重建 Activity 生效。
   *
   * 只剩一个模块时整条导航栏隐藏（单入口没有切换意义），内容区补回被导航占用的高度。
   */
  private fun rebuildBottomNav(navController: androidx.navigation.NavController) {
    // 老版本可能把模块全部隐藏，兜底为全部显示，避免出现空导航
    val visible = com.qymusic.app.config.NavModules.visible()
      .ifEmpty { com.qymusic.app.config.NavModules.ALL }
    bottomNavVisible = visible.size > 1
    syncBottomNavVisibility()

    binding.bottomNav.setItems(
      visible.map { module ->
        CompactBottomNav.Item(module.id, module.title, module.icon)
      }
    )
    binding.bottomNav.setSelectedItem(
      navController.currentDestination?.id ?: visible.first().id
    )
    // 多返回栈：切换底栏时保存/恢复各模块页面，避免每次切回首页/云端都重建并重新加载
    binding.bottomNav.setOnItemSelectedListener { itemId ->
      val current = navController.currentDestination?.id
      if (itemId == current) {
        return@setOnItemSelectedListener true
      }
      pendingTabId = itemId

      val restored = runCatching {
        val options = androidx.navigation.NavOptions.Builder()
          .setLaunchSingleTop(true)
          .setRestoreState(true)
          .setPopUpTo(navController.graph.startDestinationId, false, true)
          .setEnterAnim(R.anim.tab_fade_in)
          .setExitAnim(R.anim.tab_fade_out)
          .setPopEnterAnim(R.anim.tab_fade_in)
          .setPopExitAnim(R.anim.tab_fade_out)
          .build()
        navController.navigate(itemId, null, options)
      }.isSuccess

      if (!restored) {
        // 恢复旧返回栈失败时退回普通切换，避免底栏被选中但页面没动
        runCatching {
          val options = androidx.navigation.NavOptions.Builder()
            .setLaunchSingleTop(true)
            .setPopUpTo(navController.graph.startDestinationId, true)
            .setEnterAnim(R.anim.tab_fade_in)
            .setExitAnim(R.anim.tab_fade_out)
            .setPopEnterAnim(R.anim.tab_fade_in)
            .setPopExitAnim(R.anim.tab_fade_out)
            .build()
          navController.navigate(itemId, null, options)
        }
      }
      binding.bottomNav.post {
        if (navController.currentDestination?.id != itemId) {
          pendingTabId = 0
        }
      }
      true
    }
    navController.addOnDestinationChangedListener { _, destination, _ ->
      // pendingTabId 只在切换瞬间有效；进入设置等子页面时必须清掉，
      // 否则返回后点同一个底栏项会被旧值挡住
      pendingTabId = 0
      binding.bottomNav.setSelectedItem(destination.id)
    }

    // 当前停留在被隐藏的模块（例如隐藏首页后仍停在首页）时，切到第一个可见模块
    ensureVisibleDestination(navController)
    // 导航状态恢复可能晚于 onCreate，再补一次检查
    binding.bottomNav.post { ensureVisibleDestination(navController) }

    applyBottomMetrics()
  }

  /**
   * 如果当前页面是被隐藏的底部导航模块，跳到第一个可见模块。
   * 设置页、歌单详情等普通页面不受影响。
   */
  private fun ensureVisibleDestination(navController: androidx.navigation.NavController) {
    val visible = com.qymusic.app.config.NavModules.visible()
      .ifEmpty { com.qymusic.app.config.NavModules.ALL }
    val current = navController.currentDestination?.id
    val currentIsHiddenModule = com.qymusic.app.config.NavModules.find(current ?: -1) != null &&
      visible.none { it.id == current }
    if (current != null && !currentIsHiddenModule) {
      return
    }
    runCatching {
      val options = androidx.navigation.NavOptions.Builder()
        .setPopUpTo(navController.graph.startDestinationId, true)
        .setLaunchSingleTop(true)
        .build()
      navController.navigate(visible.first().id, null, options)
    }
  }

  /**
   * 按「导航栏是否显示 + 系统导航条高度 + 迷你播放栏高度」重新计算底部留白。
   *
   * 导航栏隐藏时不再给 56dp 预留，否则内容底部会多出一条空白。
   * 播放页展开后底部导航也会隐藏，此时同样不再预留。
   */
  private fun applyBottomMetrics() {
    if (!this::bottomBarBehavior.isInitialized) {
      return
    }
    val navReserve = if (bottomNavVisible && currentIsModule) bottomNavHeight else 0
    val peekHeight = playerBarHeight + navReserve + navigationBarInset
    if (peekHeight != lastPeekHeight) {
      lastPeekHeight = peekHeight
      bottomBarBehavior.peekHeight = peekHeight
    }
    val navMargin = navReserve + navigationBarInset
    if (navReserve != lastNavReserve || navMargin != lastNavMargin) {
      lastNavReserve = navReserve
      lastNavMargin = navMargin
      binding.navHostFragment.updateLayoutParams<ViewGroup.MarginLayoutParams> {
        bottomMargin = navMargin
      }
    }
    // 展开全屏时不再给底栏留位置，否则歌词页底部会露出一条导航栏空白
    // 面板始终使用同一尺寸，不能在展开完成时改变歌词可用高度。
    val sheetPadding = 0
    if (sheetPadding != lastSheetPadding) {
      lastSheetPadding = sheetPadding
      binding.bottomBar.updatePadding(bottom = sheetPadding)
    }
    // 磨砂背景必须铺到屏幕底部；安全区只留给内容页，否则手势条区域会露出一条纯色底。
    if (binding.mainPlayer.paddingBottom != 0) binding.mainPlayer.updatePadding(bottom = 0)
    (binding.vpMusic.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
      if (params.bottomMargin != navigationBarInset) {
        params.bottomMargin = navigationBarInset
        binding.vpMusic.layoutParams = params
      }
    }
    val fillHeight = if (bottomNavVisible && currentIsModule && !playerExpanded) {
      navigationBarInset
    } else {
      0
    }
    if (fillHeight != lastFillHeight) {
      lastFillHeight = fillHeight
      binding.bottomFill.updateLayoutParams { height = fillHeight }
      binding.bottomFill.visibility = if (fillHeight > 0) View.VISIBLE else View.GONE
    }
    val playerPadding = if (bottomBarVisible) playerBarHeight else 0
    if (playerPadding != lastPlayerPadding) {
      lastPlayerPadding = playerPadding
      binding.navHostFragment.updatePadding(bottom = playerPadding)
    }
  }

  /** 底部导航只在「有多个模块 + 停留在一级页 + 播放页未展开」时显示 */
  private fun syncBottomNavVisibility() {
    val visible = bottomNavVisible && currentIsModule && !playerExpanded
    if (visible && binding.bottomNav.visibility == View.VISIBLE &&
      binding.bottomNav.alpha == 1f && binding.bottomNav.translationY == 0f
    ) {
      return
    }
    binding.bottomNav.animate().cancel()
    if (visible) {
      binding.bottomNav.visibility = View.VISIBLE
      binding.bottomNav.animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(240)
        .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.1f, 0.25f, 1f))
        .start()
    } else {
      binding.bottomNav.animate()
        .alpha(0f)
        .translationY(binding.bottomNav.height.toFloat())
        .setDuration(180)
        .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.1f, 0.25f, 1f))
        .withEndAction {
          if (!bottomNavVisible || !currentIsModule || playerExpanded) {
            binding.bottomNav.visibility = View.INVISIBLE
          }
        }
        .start()
    }
  }

  override fun onClick(v: View) {
    super.onClick(v)
    when (v.id) {
      R.id.play_bar -> {
        mainViewModel.changeBottomBarExpand(true)
      }

      R.id.btn_close -> {
        mainViewModel.changeBottomBarExpand(false)
      }

      R.id.device_chip -> {
        SyncUi.showDevicePicker(this)
      }

      R.id.btn_prev -> {
        val remote = remoteInfo
        if (remote != null) {
          sendSyncCommand("prev")
        } else {
          val controller = appController
          if (controller == null) {
            toast("播放器还没准备好")
          } else if (controller.hasPreviousMediaItem()) {
            controller.seekToPreviousMediaItem()
          } else {
            toast("没有上一首了")
          }
        }
      }

      R.id.btn_next -> {
        val remote = remoteInfo
        if (remote != null) {
          sendSyncCommand("next")
        } else {
          val controller = appController
          if (controller == null) {
            toast("播放器还没准备好")
          } else if (controller.hasNextMediaItem()) {
            controller.seekToNextMediaItem()
          } else {
            toast("没有下一首了")
          }
        }
      }

      R.id.btn_play -> {
        // 别的设备在出声时，底栏的播放键是遥控器：命令发给服务端，
        // 由正在出声的那台设备执行
        val remote = remoteInfo
        if (remote != null) {
          sendSyncCommand(if (remote.playing) "pause" else "play")
          return
        }
        // 直接操作共享的 MediaController：原来只翻转 ViewModel 的 isPlaying，
        // 再由播放页去切歌，播放页没创建 / 状态不同步时第一下点击会被吞掉。
        val controller = appController
        if (controller != null) {
          if (controller.isPlaying) {
            controller.pause()
            mainViewModel.updateIsLoading(false)
          } else {
            mainViewModel.updateIsLoading(true)
            controller.startPlayback()
          }
        } else {
          mainViewModel.updateIsPlaying()
        }
      }

      R.id.btn_favorite -> {
        mainViewModel.addOrRemoveFavorite()
      }
    }
  }

  /** 把遥控命令发给服务端（由正在出声的设备执行） */
  private fun sendSyncCommand(type: String, positionMs: Long? = null) {
    lifecycleScope.launch {
      SyncRepository.command(type, positionMs = positionMs)
    }
  }

  /**
   * 渲染底栏的同步状态条；别的设备在出声时，底栏整条变成那台设备的遥控器。
   */
  private fun renderSyncBar(snapshot: SyncSnapshot?) {
    val synced = SPConfig.isAccountLoggedIn() && SyncRepository.isJoined
    binding.deviceChip.isVisible = true
    val remote = if (synced) SyncRepository.remoteInfo(snapshot) else null
    val wasRemote = remoteInfo != null
    remoteInfo = remote
    mainViewModel.updateRemoteActive(remote != null)

    if (!synced) {
      binding.tvDeviceChipName.text = "本机"
      binding.ivDeviceChipIcon.setImageResource(R.drawable.ic_sync_device)
      SyncUi.stylePlayerDevice(binding.deviceChip, binding.ivDeviceChipIcon, binding.tvDeviceChipName, false)
      if (wasRemote) {
        renderLocalBar()
      }
      return
    }

    // 设备胶囊：本机出声时淡淡的，别的设备出声时用主题色实底
    binding.tvDeviceChipName.text = remote?.deviceName ?: "本机"
    binding.ivDeviceChipIcon.setImageResource(
      SyncUi.iconFor(remote?.deviceId, SyncRepository.snapshot.value)
    )
    SyncUi.stylePlayerDevice(
      binding.deviceChip,
      binding.ivDeviceChipIcon,
      binding.tvDeviceChipName,
      remote != null,
    )

    if (remote == null) {
      if (wasRemote) {
        renderLocalBar()
      }
      return
    }

    // 远端在出声：显示那台设备正在放的歌，播放键 / 上一首 / 下一首都变成遥控
    binding.btnFavorite.isVisible = false
    binding.playLoading.isVisible = false
    binding.btnPlay.alpha = 1f
    binding.musicName.text = remote.track?.name.orEmpty()
    binding.musicArtist.text = remote.track?.artist.orEmpty()
    binding.btnPlay.setImageResource(
      if (remote.playing) R.drawable.baseline_pause_24 else R.drawable.baseline_play_arrow_24
    )
    loadBarCover(remote.track?.pic.orEmpty())
  }

  /** 用本机播放器状态重新渲染底栏（从远端控制切回本机出声时用） */
  private fun renderLocalBar() {
    val model = mainViewModel.musicModel.value
    binding.btnFavorite.isVisible = false
    binding.musicName.text = model.name
    binding.musicArtist.text = model.artist
    binding.btnFavorite.isSelected = model.isFavorite
    binding.btnPlay.setImageResource(
      if (mainViewModel.isPlaying.value) R.drawable.baseline_pause_24
      else R.drawable.baseline_play_arrow_24
    )
    loadBarCover(model.showPic)
  }

  private fun loadBarCover(pic: Any?) {
    if (pic == lastCoverPic) {
      return
    }
    lastCoverPic = pic
    binding.miniGlass.setArtwork(pic)
    binding.fullGlass.rounded = false
    binding.fullGlass.setArtwork(pic)
    Glide.with(this)
      .load(pic)
      .transform(RoundedCorners(8.dp))
      .into(binding.musicCover)
  }

  /** 同步状态条显示 / 隐藏后底栏高度会变，重新测量一次 */
  private fun refreshPlayerBarHeight() {
    binding.playBar.post {
      if (binding.playBar.height > 0 && binding.playBar.height != playerBarHeight) {
        playerBarHeight = binding.playBar.height
        applyBottomMetrics()
      }
    }
    binding.playBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
      if (bottom - top != oldBottom - oldTop && bottom > top) {
        playerBarHeight = bottom - top
        applyBottomMetrics()
        ViewCompat.requestApplyInsets(binding.coordinator)
      }
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  override fun initView() {

    val titles = arrayOf("歌曲", "歌词")
    val fragments = listOf(MusicPlayFragment(), LyricsFragment())
    val vpMusic = binding.vpMusic

    vpMusic.apply {
      offscreenPageLimit = 2
      adapter = FragmentAdapter(fragments)
      fixNestedScroll()
    }

    TabLayoutMediator(binding.tab, vpMusic) { tab, position ->
      tab.text = titles[position]
    }.attach()

    // Activity 重建后回到上次的「歌曲 / 歌词」页
    vpMusic.setCurrentItem(UiStateStore.mainViewPagerPage.coerceIn(0, 1), false)

    val bottomBar = binding.bottomBar
    // Z 轴只用于控件排序；全屏面板边缘不投影，避免系统导航安全区看起来被切成两块。
    bottomBar.outlineProvider = null
    binding.mainPlayer.outlineProvider = null
    bottomBarBehavior = BottomSheetBehavior.from(bottomBar)
    // 折叠时播放面板完全透明且不接收触摸，否则会挡住下面的底部导航
    binding.mainPlayer.visibility = View.INVISIBLE
    // 新增的遥控按钮 / 同步状态条：显式绑定，避免依赖 DataBinding 的 hit 适配器
    binding.btnPrev.setOnClickListener { onClick(it) }
    binding.btnNext.setOnClickListener { onClick(it) }
    binding.deviceChip.setOnClickListener { onClick(it) }
    binding.playBar.contentDescription = "打开播放器"
    binding.playBar.setOnClickListener {
      bottomBarBehavior.state = BottomSheetBehavior.STATE_EXPANDED
    }
    // 播放栏要盖在底部导航之上，否则导航会压住播放控件
    bottomBar.elevation = 12.dp.toFloat()
    // 播放栏是 BottomSheet，层级更高；把底栏抬到同一层级以上，
    // 否则播放时折叠的透明面板会吃掉底栏点击，表现为首页/云端切不了
    binding.bottomNav.elevation = 12.dp.toFloat()
    binding.bottomNav.bringToFront()
    binding.playBar.post {
      if (binding.playBar.height > 0) {
        playerBarHeight = binding.playBar.height
        applyBottomMetrics()
      }
    }
    // 用根布局接收 insets：播放栏隐藏时也能正确给底部导航和内容留出空间
    ViewCompat.setOnApplyWindowInsetsListener(binding.coordinator) { v, insets ->
      val navigationBarHeight =
        insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
      navigationBarInset = navigationBarHeight
      val statusBarHeight = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
      // Material 默认会测成约 80dp；这里明确压成 56dp 内容区，
      // 系统导航区由独立底色承接，底栏本身不再被 padding 撑高。
      binding.bottomNav.updateLayoutParams<ViewGroup.MarginLayoutParams> {
        height = bottomNavHeight
        bottomMargin = navigationBarHeight
      }
      binding.bottomNav.updatePadding(bottom = 0)
      binding.bottomNav.post {
        binding.bottomNav.getChildAt(0)?.updateLayoutParams {
          height = bottomNavHeight
        }
      }
      applyBottomMetrics()
      binding.mainPlayer.updateLayoutParams<ViewGroup.MarginLayoutParams> {
        topMargin = statusBarHeight + 10.dp
      }
      insets
    }

    val playerSheetCallback = object : BottomSheetBehavior.BottomSheetCallback() {
      override fun onSlide(view: View, offset: Float) {
        if (offset > 0f && !playerExpanded) {
          playerExpanded = true
          syncBottomNavVisibility()
        }
        binding.mainPlayer.translationZ = if (offset == 0f) -10f else 10f
        binding.mainPlayer.alpha = offset
        // 展开时轻微放大，收起时缩小，和页面切换的「上浮」手感一致
        val playerScale = 1f
        binding.mainPlayer.scaleX = playerScale
        binding.mainPlayer.scaleY = playerScale
        binding.mainPlayer.visibility = if (offset > 0f) View.VISIBLE else View.INVISIBLE
        binding.playBar.alpha = 1 - offset
        val barScale = 1f - 0.04f * offset
        binding.playBar.scaleX = barScale
        binding.playBar.scaleY = barScale
        // 拖动过程中不改布局（peek/margin/导航可见性），只在真正展开 / 折叠后切换，
        // 否则歌词页展开再收起时内容会跟着重新测量，看起来像页面在跳动。
      }

      override fun onStateChanged(v: View, state: Int) {
        // 如果是展开的状态
        if (state == BottomSheetBehavior.STATE_EXPANDED) {
          binding.mainPlayer.visibility = View.VISIBLE
          binding.mainPlayer.alpha = 1f
          binding.mainPlayer.scaleX = 1f
          binding.mainPlayer.scaleY = 1f
          binding.mainPlayer.translationZ = 10f
          binding.playBar.alpha = 0f
          // 同步状态给 ViewModel
          mainViewModel.changeBottomBarExpand(true)
          // 恢复状态时可能没有滑动回调，这里补一次，确保展开后底栏已收起
          if (!playerExpanded) {
            playerExpanded = true
            syncBottomNavVisibility()
            applyBottomMetrics()
          }
          // 不隐藏系统栏，避免 insets 变化导致页面整体上移；用透明系统栏铺满即可
          binding.bottomBar.setBackgroundColor(
            com.google.android.material.color.MaterialColors.getColor(
              binding.bottomBar,
              com.google.android.material.R.attr.colorSurface
            )
          )
          // 如果当前不是亮色状态栏
          if (!windowInsetsController.isAppearanceLightStatusBars) {
            // 设置亮色状态栏
            windowInsetsController.isAppearanceLightStatusBars = true
            isLightStatusBar = false
          } else {
            isLightStatusBar = true
          }
        } else if (state == BottomSheetBehavior.STATE_COLLAPSED) {
          binding.mainPlayer.visibility = View.INVISIBLE
          binding.mainPlayer.alpha = 0f
          binding.playBar.alpha = 1f
          binding.playBar.scaleX = 1f
          binding.playBar.scaleY = 1f
          binding.bottomBar.setBackgroundColor(Color.TRANSPARENT)
          mainViewModel.changeBottomBarExpand(false)
          if (playerExpanded) {
            playerExpanded = false
            syncBottomNavVisibility()
            applyBottomMetrics()
          }
          if (isLightStatusBar != windowInsetsController.isAppearanceLightStatusBars) {
            windowInsetsController.isAppearanceLightStatusBars = isLightStatusBar
          }
        }
      }
    }
    bottomBarBehavior.addBottomSheetCallback(playerSheetCallback)
    // 系统恢复 BottomSheet 为展开状态时不保证再发状态回调，主动同步可见层级。
    bottomBar.post { playerSheetCallback.onStateChanged(bottomBar, bottomBarBehavior.state) }
  }

  override fun onDestroy() {
    appController?.removeListener(this)
    appController?.release()
    appController = null
    super.onDestroy()
  }

  private fun connectPlayerController() {
    if (appController != null) {
      return
    }
    val token = SessionToken(this, ComponentName(this, MusicService::class.java))
    val future = MediaController.Builder(this, token).buildAsync()
    future.addListener({
      val controller = runCatching { future.get() }.getOrNull() ?: return@addListener
      appController = controller
      controller.addListener(this)
      controller.currentMediaItem?.mediaMetadata?.getMusicInfo()?.let { model ->
        if (model.id != 0L) {
          lifecycleScope.launch {
            mainViewModel.updateMusicModel(model)
          }
        }
      }
      mainViewModel.updateIsPlaying(controller.isPlaying)
      syncPlaybackLoading(controller)
      mainViewModel.updateRepeatMode(controller.repeatMode)
      mainViewModel.updateCurrentPosition(controller.currentPosition)
    }, MoreExecutors.directExecutor())
  }

  override fun onIsPlayingChanged(isPlaying: Boolean) {
    mainViewModel.updateIsPlaying(isPlaying)
    appController?.let { syncPlaybackLoading(it) }
  }

  override fun onPlaybackStateChanged(playbackState: Int) {
    appController?.let { syncPlaybackLoading(it) }
  }

  override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
    appController?.let { syncPlaybackLoading(it) }
  }

  /**
   * 播放按钮的“加载中”状态：
   * playWhenReady 已经为 true，但播放器还在 IDLE / BUFFERING，说明正在解析或缓冲。
   * 这期间一直显示转圈，直到真正 isPlaying，或者加载失败后由 MusicService 暂停。
   */
  private fun syncPlaybackLoading(controller: Player) {
    val loading = controller.playWhenReady &&
      !controller.isPlaying &&
      controller.playbackState != Player.STATE_ENDED
    mainViewModel.updateIsLoading(loading)
  }

  override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
    val model = mediaItem?.mediaMetadata?.getMusicInfo() ?: return
    if (model.id == 0L) {
      return
    }
    lifecycleScope.launch {
      mainViewModel.updateMusicModel(model)
    }
  }

  override fun onPause() {
    UiStateStore.mainViewPagerPage = binding.vpMusic.currentItem
    UiStateStore.mainBottomBarExpanded =
      bottomBarBehavior.state == BottomSheetBehavior.STATE_EXPANDED
    super.onPause()
  }

  override fun initData() {
    binding.m = mainViewModel
    binding.lifecycleOwner = this

    lifecycleScope.launch {
      // 监听底栏的展开与折叠、是否显示
      launch {
        mainViewModel.bottomBarUIState.collect { uIState ->
          applyBottomBarState(uIState)
        }
      }
      // 跨设备同步：别的设备在出声时，底栏显示那台设备的歌并变成遥控器
      launch {
        SyncRepository.snapshot.collect { snapshot ->
          renderSyncBar(snapshot)
        }
      }
      // 迷你播放栏的歌曲信息：不依赖 DataBinding 的 StateFlow 支持，直接同步
      launch {
        mainViewModel.musicModel.collect { model ->
          if (remoteInfo != null) {
            // 远端在出声，底栏显示的是那台设备的歌，不要被本机状态覆盖
            return@collect
          }
          binding.musicName.text = model.name
          binding.musicArtist.text = model.artist
          binding.btnFavorite.isSelected = model.isFavorite
          // 收藏状态变化也会重新发出 musicModel，封面没变就不再解码一次
          loadBarCover(model.showPic)
        }
      }
      // 播放/暂停按钮图标
      launch {
        mainViewModel.isPlaying.collect { playing ->
          if (remoteInfo != null) {
            return@collect
          }
          binding.btnPlay.setImageResource(
            if (playing) R.drawable.baseline_pause_24 else R.drawable.baseline_play_arrow_24
          )
        }
      }
      // 缓冲 / 准备阶段：播放图标让位给转圈，避免点了看起来没反应
      launch {
        mainViewModel.isLoading.collect { loading ->
          if (remoteInfo != null) {
            return@collect
          }
          binding.playLoading.isVisible = loading
          binding.btnPlay.alpha = if (loading) 0f else 1f
        }
      }
    }

    // 从后台 / Activity 重建回来时，恢复播放面板展开状态
    if (UiStateStore.mainBottomBarExpanded) {
      binding.root.postDelayed({
        if (!isFinishing && !isDestroyed) {
          mainViewModel.changeBottomBarExpand(true)
        }
      }, 600)
    }
  }

  private fun setFullscreen(fullscreen: Boolean) {
    // 采用透明系统栏铺满，不隐藏系统栏；隐藏会改变 insets，导致页面整体上移
    if (!this::windowInsetsController.isInitialized) {
      windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
    }
    windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
  }

  /**
   * 应用底部播放栏状态：没有播放歌曲时整条隐藏，底部内容也不再留出空位。
   */
  private fun applyBottomBarState(state: MainViewModel.BottomBarState) {
    bottomBarVisible = state.isVisible
    binding.bottomBar.visibility = if (state.isVisible) View.VISIBLE else View.GONE
    // 底部留白统一交给 applyBottomMetrics（内部有变更去重），
    // 不要在这里再 updatePadding 一次，否则每次切歌都会白白触发一轮布局。
    applyBottomMetrics()

    if (state.isVisible) {
      if (state.isExpanded && !playerExpanded) {
        playerExpanded = true
        syncBottomNavVisibility()
      }
      setFullscreen(state.isExpanded)
      bottomBarBehavior.state =
        if (state.isExpanded) BottomSheetBehavior.STATE_EXPANDED else BottomSheetBehavior.STATE_COLLAPSED
    } else {
      setFullscreen(false)
      if (bottomBarBehavior.state != BottomSheetBehavior.STATE_COLLAPSED) {
        bottomBarBehavior.state = BottomSheetBehavior.STATE_COLLAPSED
      }
    }
  }
}

package com.qymusic.app

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import android.widget.TextView
import androidx.core.content.pm.PackageInfoCompat
import androidx.appcompat.app.AppCompatDelegate
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.drake.brv.utils.BRV
import com.drake.engine.base.Engine
import com.drake.net.NetConfig
import com.drake.net.exception.HttpResponseException
import com.drake.net.exception.NetConnectException
import com.drake.net.exception.NetSocketTimeoutException
import com.drake.net.exception.NetworkingException
import com.drake.net.interceptor.LogRecordInterceptor
import com.drake.net.interceptor.RequestInterceptor
import com.drake.net.interfaces.NetErrorHandler
import com.drake.net.okhttp.setConverter
import com.drake.net.okhttp.setDebug
import com.drake.net.okhttp.setDialogFactory
import com.drake.net.okhttp.setRequestInterceptor
import com.drake.net.request.BaseRequest
import com.drake.statelayout.StateConfig
import com.drake.tooltip.ToastConfig
import com.drake.tooltip.dialog.BubbleDialog
import com.drake.tooltip.toast
import com.scwang.smart.refresh.footer.ClassicsFooter
import com.scwang.smart.refresh.header.MaterialHeader
import com.scwang.smart.refresh.layout.SmartRefreshLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Cache
import org.litepal.LitePal
import com.qymusic.app.config.Api
import com.qymusic.app.utils.CrashHandler
import com.qymusic.app.utils.DatabaseMigration
import com.qymusic.app.utils.converter.SerializationConverter
import java.util.concurrent.TimeUnit

@UnstableApi
class QYMusicApplication : Application() {

  companion object {
    @SuppressLint("StaticFieldLeak")
    lateinit var context: Context

    @Volatile
    private var mediaCache: SimpleCache? = null

    /** 应用级后台任务，不随页面销毁取消（启动预取等） */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun launchInApp(block: suspend CoroutineScope.() -> Unit): Job = appScope.launch { block() }

    /**
     * 获取（必要时创建）2GB 媒体缓存。
     *
     * SimpleCache 构造时会扫描磁盘上的缓存索引，冷启动主线程执行会拖慢首帧；
     * 启动页会在后台线程预热，播放服务随后直接复用同一个实例。
     */
    @JvmStatic
    fun getSimpleCache(appContext: Context = context): SimpleCache {
      mediaCache?.let { return it }
      synchronized(this) {
        mediaCache?.let { return it }
        val cache = SimpleCache(
          java.io.File(appContext.cacheDir, "media_cache"),
          LeastRecentlyUsedCacheEvictor(2028L * 1024 * 1024),
          StandaloneDatabaseProvider(appContext)
        )
        mediaCache = cache
        return cache
      }
    }
  }

  override fun onCreate() {
    super.onCreate()
    context = this

    // 已移除的 ChKSz 音源可能给旧版本留下密钥，升级后立即清掉。
    val legacyPrefs = getSharedPreferences(com.qymusic.app.utils.SpUtils.DEFAULT_KEY, MODE_PRIVATE)
    if (legacyPrefs.contains("third_party_enabled") || legacyPrefs.contains("third_party_key")) {
      legacyPrefs.edit()
        .remove("third_party_enabled")
        .remove("third_party_key")
        .apply()
    }

    // 已登录 QY 账号时启动就把云端平台登录态拉下来
    if (com.qymusic.app.config.SPConfig.isAccountLoggedIn()) {
      launchInApp { com.qymusic.app.account.CredentialSync.downloadAll() }
    }

    // 应用用户选择的主题（-1 跟随系统 / 1 浅色 / 2 深色）
    AppCompatDelegate.setDefaultNightMode(com.qymusic.app.config.SPConfig.themeMode())

    CrashHandler.getInstance().init()

    // 上次若在超级岛脉冲中途被杀，启动时把 XMSF 网络恢复默认
    com.qymusic.app.utils.lyric.ShizukuXmsfHelper.restoreAsync(this)

    // 媒体缓存不在这里创建：SimpleCache 构造会扫描缓存目录，
    // 改由 SplashActivity 在后台线程预热（见 getSimpleCache）。

    // 安全检查
    // com.qymusic.app.utils.SecurityManager.check(this)

    BRV.modelId = BR.m
    Engine.initialize(this)
    ToastConfig.initialize(this)
    // 老版本数据库文件名是 music-killer.db，先迁移到 qy-music.db 再交给 LitePal
    DatabaseMigration.migrateLegacyDatabaseName(this)
    LitePal.initialize(this)
    // 兜底迁移：补齐历史数据库缺失的字段（如收藏表 source），避免查询直接抛错
    DatabaseMigration.ensureSchema()
    // 网络请求配置
    initNetConfig()
    // StateLayout 配置
    initStateConfig()
    // 刷新视图
    initSmartRefreshLayout()
  }

  /** 网络请求配置 */
  private fun initNetConfig() {
    val packageInfo = packageManager.getPackageInfo(packageName, PackageManager.GET_ACTIVITIES)
    val versionCode = PackageInfoCompat.getLongVersionCode(packageInfo)
    // Net 初始化
    NetConfig.initialize(Api.BASE_API, this) {
      // 连接超时时间
      connectTimeout(20, TimeUnit.SECONDS)
      // 读取超时时间
      readTimeout(30, TimeUnit.SECONDS)
      // 写入超时时间
      writeTimeout(30, TimeUnit.SECONDS)
      setDebug(false) // 账号、Cookie 与备份请求不能进入通用 HTTP 调试日志。
      // 默认不开启缓存
      cache(Cache(cacheDir, 1024 * 1024 * 128))
      // setConverter(GsonConverter())
      // 设置响应转换器，自动进行序列化和反序列化
      setConverter(SerializationConverter())
      // 添加日志拦截器
      // addInterceptor(RefreshTokenInterceptor())
      // 设置请求拦截器
      setRequestInterceptor(
        object : RequestInterceptor {
          override fun interceptor(request: BaseRequest) {
            // app 版本加入到请求头中
            request.addHeader("Version", versionCode.toString())
            // 平台信息
            request.addHeader("Platform", "android")
            request.addHeader("X-Device-Id", com.qymusic.app.sync.SyncRepository.deviceId)
            request.addHeader("X-Device-Name", "Android " + android.os.Build.MODEL.replace(Regex("[^\\x20-\\x7E]"), ""))
            request.addHeader("X-Device-Platform", "android")

            // 安全请求头
            val timestamp = System.currentTimeMillis().toString()
            request.addHeader("Timestamp", timestamp)
            request.addHeader("Sign", getSign(timestamp, versionCode.toString()))

            // 统一处理用户凭证
            /*UserUtils.getToken()?.let {
              request.addHeader("Authorization", it)
            }*/
          }
        }
      )

      // 配置全局加载 loading 效果
      setDialogFactory {
        BubbleDialog(it).apply {
          setCancelable(false)
          setCanceledOnTouchOutside(false)
        }
      }
    }

    // 兜底：drake 自带的英文异常统一转成中文提示
    NetConfig.errorHandler = object : NetErrorHandler {
      override fun onError(e: Throwable) {
        val message = e.message.orEmpty()
        if (message.contains("unexpected error occurred in the converter", ignoreCase = true)) {
          toast("数据解析失败，请稍后重试")
        } else {
          NetErrorHandler.DEFAULT.onError(e)
        }
      }

      override fun onStateError(e: Throwable, view: View) {
        NetErrorHandler.DEFAULT.onStateError(e, view)
      }
    }
  }

  /** StateLayout 全局配置 */
  private fun initStateConfig() {
    // StateLayout 初始化
    StateConfig.apply {
      loadingLayout = R.layout.layout_loading
      errorLayout = R.layout.layout_error
      emptyLayout = R.layout.layout_empty
      // 设置重试id
      setRetryIds(R.id.error_msg)
      onError { error ->
        startAnimation()
        findViewById<TextView>(R.id.error_msg).text = handleNetworkStatus(error)
      }
      onEmpty { tag ->
        if (tag is String) {
          findViewById<TextView>(R.id.empty_tips).text = tag
        }
        startAnimation()
      }
      onContent { startAnimation() }
      onLoading { startAnimation() }
    }
  }

  /** 处理网络状态 */
  private fun View.handleNetworkStatus(error: Any?): String {
    return when (error) {
      is NetworkingException -> getString(com.drake.net.R.string.net_error)
      is NetConnectException -> getString(com.drake.net.R.string.net_connect_error)
      is NetSocketTimeoutException -> getString(com.drake.net.R.string.net_connect_timeout_error)
      is HttpResponseException -> {
        when (error.response.code) {
          200 -> {
            if (tag == "401") {
              getString(R.string.please_login)
            } else (error.message ?: getString(com.drake.net.R.string.net_other_error))
          }

          401 -> {
            // UserUtils.exitLogin()
            getString(R.string.please_login)
          }

          500 -> getString(com.drake.net.R.string.net_server_error)
          else -> getString(R.string.error_tips)
        }
      }

      is RuntimeException -> error.message ?: getString(R.string.error_tips)
      else -> getString(R.string.error_tips)
    } + ", 点击刷新重试"
  }

  /** 配置刷新的 Header 和 Footer */
  private fun initSmartRefreshLayout() {
    SmartRefreshLayout.setDefaultRefreshHeaderCreator { _, _ -> MaterialHeader(this) }
    SmartRefreshLayout.setDefaultRefreshFooterCreator { _, _ -> ClassicsFooter(this) }
  }

  private fun View.startAnimation() {
    // 先将视图隐藏然后在800毫秒内渐变显示视图
    animate().setDuration(0).alpha(0F).withEndAction { animate().setDuration(800).alpha(1F) }
  }

  private external fun getSign(timestamp: String, version: String): String

  init {
    System.loadLibrary("qymusic")
  }
}

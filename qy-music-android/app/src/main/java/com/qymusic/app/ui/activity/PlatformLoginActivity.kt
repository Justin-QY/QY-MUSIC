package com.qymusic.app.ui.activity

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.databinding.DataBindingUtil
import androidx.lifecycle.lifecycleScope
import com.drake.net.Get
import com.drake.tooltip.toast
import kotlinx.coroutines.launch
import com.qymusic.app.R
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.ActivityNeteaseLoginBinding
import com.qymusic.app.model.PlatformAccount
import com.qymusic.app.utils.SodaApi

/**
 * 云端账号登录（网易云 / QQ 音乐 / 酷狗概念版 / 汽水通用）。
 *
 * 登录页在 WebView 内完成，登录成功后从请求头抓取 Cookie（多数是 HttpOnly），
 * 再调服务端换取账号信息，只保存在本机。
 */
class PlatformLoginActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PLATFORM = "platform"

        const val PLATFORM_NETEASE = "netease"
        const val PLATFORM_QQ = "qq"
        const val PLATFORM_KUGOU = "kugou"
        const val PLATFORM_SODA = "soda"

        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        const val VIEWPORT_JS =
            "(function(){var m=document.querySelector('meta[name=\"viewport\"]');" +
                "if(!m){m=document.createElement('meta');m.name='viewport';" +
                "(document.head||document.documentElement).appendChild(m);}" +
                "m.setAttribute('content','width=1280');})()"

        private val CONFIG = mapOf(
            PLATFORM_NETEASE to LoginConfig(
                "https://music.163.com/#/login",
                listOf("https://music.163.com"),
                listOf("MUSIC_U="),
                Api.NETEASE_ACCOUNT,
                false
            ),
            PLATFORM_QQ to LoginConfig(
                "https://y.qq.com/",
                listOf(
                    "https://y.qq.com", "https://u.y.qq.com", "https://c.y.qq.com",
                    "https://graph.qq.com", "https://ssl.ptlogin2.qq.com"
                ),
                listOf("qqmusic_key=", "qm_keyst="),
                Api.QQ_ACCOUNT,
                true
            ),
            PLATFORM_KUGOU to LoginConfig(
                "https://www.kugou.com/",
                listOf(
                    "https://www.kugou.com", "https://m.kugou.com",
                    "https://login-user.kugou.com"
                ),
                // 未登录时也会下发其他 Cookie，用 userid 判断是否真正登录
                listOf("userid="),
                Api.KUGOU_ACCOUNT,
                true
            ),
            PLATFORM_SODA to LoginConfig(
                "",
                listOf(
                    "https://api.qishui.com",
                    "https://www.qishui.com",
                    "https://bff-pc.qishui.com",
                ),
                listOf("sessionid=", "sessionid_ss=", "sid_tt=", "sid_guard="),
                "",
                true
            ),
        )

        private data class LoginConfig(
            val url: String,
            val cookieDomains: List<String>,
            val cookieKeys: List<String>,
            val accountApi: String,
            val desktop: Boolean,
        )
    }

    private lateinit var binding: ActivityNeteaseLoginBinding
    private lateinit var config: LoginConfig
    private lateinit var platform: String
    private var handled = false
    private var lastAttemptAt = 0L
    private var pollRunnable: Runnable? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DataBindingUtil.setContentView(this, R.layout.activity_netease_login)

        platform = intent.getStringExtra(EXTRA_PLATFORM) ?: PLATFORM_NETEASE
        config = CONFIG[platform] ?: CONFIG.getValue(PLATFORM_NETEASE)

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webView, true)
        // 每次登录都使用干净会话，避免直接命中上次登录态
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()

        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            userAgentString = if (config.desktop) DESKTOP_UA else MOBILE_UA
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val scheme = request?.url?.scheme?.lowercase()
                return scheme != "https" && scheme != "http"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.progress.visibility = android.view.View.GONE
                if (config.desktop) {
                    view?.evaluateJavascript(VIEWPORT_JS, null)
                }
                checkCookie()
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val cookieHeader = request?.requestHeaders?.get("Cookie")
                // 只把请求头当触发信号：真正保存的是合并后的完整 Cookie，
                // 避免只拿到某个子域的半截 Cookie 导致换账号信息失败
                if (!cookieHeader.isNullOrBlank() && matchesCookie(cookieHeader)) {
                    checkCookie()
                }
                return super.shouldInterceptRequest(view, request)
            }
        }

        if (platform == PLATFORM_SODA) {
            loadSodaQrPage()
        } else {
            binding.webView.loadUrl(config.url)
        }
        startCookiePolling()
    }

    private fun loadSodaQrPage() {
        binding.progress.visibility = android.view.View.VISIBLE
        lifecycleScope.launch {
            try {
                val challenge = SodaApi.createLoginChallenge()
                if (challenge.expiresAt <= System.currentTimeMillis()) {
                    throw IllegalStateException("汽水登录二维码已过期")
                }
                val image = challenge.image.substringAfter("base64,", challenge.image)
                val html = """
                    <!doctype html>
                    <html><head><meta name="viewport" content="width=device-width,initial-scale=1">
                    <style>
                    body{margin:0;min-height:100vh;display:flex;flex-direction:column;
                    align-items:center;justify-content:center;background:#f8f8fb;color:#1d1b20;
                    font-family:sans-serif}img{width:260px;height:260px;background:#fff;
                    border-radius:24px;padding:12px;box-shadow:0 12px 40px #0001}
                    p{margin:20px 16px;text-align:center;font-size:15px;color:#49454f}</style>
                    </head><body><img alt="汽水登录二维码" src="data:image/png;base64,$image">
                    <p id="status">请使用汽水音乐 App 扫码</p></body></html>
                """.trimIndent()
                binding.webView.loadDataWithBaseURL(
                    null,
                    html,
                    "text/html",
                    "UTF-8",
                    null,
                )
                pollSoda(challenge.token, challenge.expiresAt)
            } catch (e: Exception) {
                binding.progress.visibility = android.view.View.GONE
                toast(e.message?.takeIf { it.isNotBlank() } ?: "汽水登录页加载失败")
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }

    private fun pollSoda(token: String, expiresAt: Long) {
        lifecycleScope.launch {
            var failures = 0
            while (!handled) {
                if (System.currentTimeMillis() > expiresAt) {
                    setSodaStatus("二维码已过期，请返回刷新")
                    return@launch
                }
                kotlinx.coroutines.delay(2000)
                val result = try {
                    SodaApi.pollLogin(token)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    if (failures >= 3) {
                        setSodaStatus("网络异常，请返回刷新")
                        return@launch
                    }
                    continue
                }
                failures = 0
                when (result.status) {
                    "success" -> {
                        setSodaStatus("登录成功")
                        handleCookie(result.cookie)
                        return@launch
                    }
                    "scanned" -> setSodaStatus(
                        result.message.ifBlank { "已扫码，请在手机上确认" }
                    )
                    "verify" -> {
                        setSodaStatus(result.message.ifBlank { "请改用 Cookie 登录" })
                        return@launch
                    }
                    "expired" -> {
                        setSodaStatus("二维码已过期，请返回刷新")
                        return@launch
                    }
                    "failed" -> {
                        setSodaStatus(result.message.ifBlank { "登录已取消" })
                        return@launch
                    }
                }
            }
        }
    }

    private fun setSodaStatus(message: String) {
        val escaped = message
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "")
        binding.webView.evaluateJavascript(
            "document.getElementById('status').textContent='$escaped'",
            null,
        )
    }

    private fun startCookiePolling() {
        val runnable = object : Runnable {
            override fun run() {
                checkCookie()
                binding.webView.postDelayed(this, 800)
            }
        }
        pollRunnable = runnable
        binding.webView.postDelayed(runnable, 800)
    }

    private fun matchesCookie(cookie: String): Boolean {
        if (config.cookieKeys.none { cookie.contains(it) }) {
            return false
        }
        if (platform == PLATFORM_SODA) {
            return SodaApi.hasLoginCookie(cookie)
        }
        // 酷狗退出登录后仍会保留 userid=0，需要排除
        if (platform == PLATFORM_KUGOU) {
            val uid = Regex("(?:^|;\\s*)userid=(\\d+)").find(cookie)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            return uid > 0
        }
        return true
    }

    /** QQ/酷狗的登录 Cookie 分散在多个子域，需要合并读取 */
    private fun readCookies(): String {
        val merged = LinkedHashMap<String, String>()
        config.cookieDomains.forEach { domain ->
            val header = runCatching {
                CookieManager.getInstance().getCookie(domain)
            }.getOrNull() ?: return@forEach
            header.split(";").forEach { part ->
                val index = part.indexOf('=')
                if (index > 0) {
                    merged.putIfAbsent(
                        part.substring(0, index).trim(),
                        part.substring(index + 1).trim()
                    )
                }
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun checkCookie() {
        val cookie = readCookies()
        if (cookie.isNotBlank() && matchesCookie(cookie)) {
            handleCookie(cookie)
        }
    }

    private fun handleCookie(cookie: String) {
        if (handled) {
            return
        }
        // 登录过程中 Cookie 会逐步补齐，失败后 3 秒内不重复请求，避免刷屏
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < 3000) {
            return
        }
        handled = true
        lastAttemptAt = now
        binding.progress.visibility = android.view.View.VISIBLE
        lifecycleScope.launch {
            try {
                val account = if (platform == PLATFORM_SODA) {
                    SodaApi.fetchAccount(cookie)
                } else {
                    Get<PlatformAccount>(config.accountApi) {
                        addQuery("cookie", cookie)
                    }.await()
                }
                when (platform) {
                    PLATFORM_QQ -> SPConfig.saveQqLogin(
                        cookie, account.userId.toString(), account.nickname, account.avatarUrl
                    )
                    PLATFORM_KUGOU -> SPConfig.saveKugouLogin(
                        cookie, account.userId, account.nickname, account.avatarUrl
                    )
                    PLATFORM_SODA -> SPConfig.saveSodaLogin(
                        cookie, account.userId, account.nickname, account.avatarUrl
                    )
                    else -> SPConfig.saveNeteaseLogin(
                        cookie, account.userId, account.nickname, account.avatarUrl
                    )
                }
                toast("登录成功" + if (account.nickname.isBlank()) "" else "：" + account.nickname)
                setResult(RESULT_OK)
                // 登录凭据已经拿到，清掉 WebView 里的会话，避免切换账号时复用
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                finish()
            } catch (e: Exception) {
                handled = false
                binding.progress.visibility = android.view.View.GONE
                toast("账号信息获取失败，请确认已登录完成")
            }
        }
    }

    override fun onDestroy() {
        pollRunnable?.let { binding.webView.removeCallbacks(it) }
        pollRunnable = null
        binding.webView.stopLoading()
        binding.webView.destroy()
        super.onDestroy()
    }
}

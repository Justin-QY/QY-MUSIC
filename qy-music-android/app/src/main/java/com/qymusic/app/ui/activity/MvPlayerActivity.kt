package com.qymusic.app.ui.activity

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.qymusic.app.R
import com.qymusic.app.model.MvInfoModel
import kotlinx.serialization.json.Json

/**
 * 独立 MV 播放页。视频由 WebView 承载，三平台统一使用服务端返回的地址和清晰度。
 */
class MvPlayerActivity : ComponentActivity() {

  companion object {
    private const val TAG = "MvPlayerActivity"
    const val EXTRA_MV_JSON = "mv_json"
    const val EXTRA_MV_JSON_BASE64 = "mv_json_base64"
  }

  private lateinit var webView: WebView
  private lateinit var progress: ProgressBar
  private lateinit var chromeClient: WebChromeClient
  private var customView: View? = null
  private var customViewCallback: WebChromeClient.CustomViewCallback? = null

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_mv_player)
    webView = findViewById(R.id.mv_web_view)
    progress = findViewById(R.id.mv_progress)

    val directJson = intent.getStringExtra(EXTRA_MV_JSON).orEmpty()
    val encodedJson = intent.getStringExtra(EXTRA_MV_JSON_BASE64).orEmpty()
    Log.i(TAG, "MV payload lengths: direct=${directJson.length}, base64=${encodedJson.length}")
    val raw = directJson.ifBlank {
      encodedJson
        ?.let { encoded ->
          runCatching {
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
          }.getOrDefault("")
        }
        .orEmpty()
    }
    val info = runCatching { Json.decodeFromString<MvInfoModel>(raw) }.getOrNull()
    if (info == null) {
      Log.e(TAG, "MV payload decode failed, rawLength=${raw.length}")
      finish()
      return
    }

    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      mediaPlaybackRequiresUserGesture = false
      mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
      allowFileAccess = false
      allowContentAccess = false
    }
    webView.setBackgroundColor(0xff09090c.toInt())
    webView.webViewClient = object : WebViewClient() {
      override fun onPageFinished(view: WebView?, url: String?) {
        progress.visibility = View.GONE
      }
    }
    chromeClient = object : WebChromeClient() {
      override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        customView?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        customView = view
        customViewCallback = callback
        view?.let {
          findViewById<android.view.ViewGroup>(R.id.mv_root).addView(
            it,
            android.widget.FrameLayout.LayoutParams(
              android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
              android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            ),
          )
        }
      }

      override fun onHideCustomView() {
        customView?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
      }
    }
    webView.webChromeClient = chromeClient
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        if (customView != null) {
          chromeClient.onHideCustomView()
        } else {
          isEnabled = false
          onBackPressedDispatcher.onBackPressed()
        }
      }
    })
    webView.loadDataWithBaseURL(
      "https://qy-music.local/",
      buildHtml(info),
      "text/html",
      "UTF-8",
      null,
    )
  }

  override fun onPause() {
    webView.onPause()
    webView.pauseTimers()
    super.onPause()
  }

  override fun onResume() {
    super.onResume()
    webView.resumeTimers()
    webView.onResume()
  }

  override fun onDestroy() {
    webView.stopLoading()
    webView.loadUrl("about:blank")
    webView.destroy()
    super.onDestroy()
  }

  private fun buildHtml(info: MvInfoModel): String {
    val payload = Json.encodeToString(MvInfoModel.serializer(), info)
      .replace("<", "\\u003c")
      .replace("\u2028", "\\u2028")
      .replace("\u2029", "\\u2029")
    return """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<style>
:root{color-scheme:dark;--red:#e82c3a;--text:#f4f4f7;--weak:#a4a4b2;--line:rgba(255,255,255,.12)}
*{box-sizing:border-box}html,body{width:100%;height:100%;margin:0;background:#09090c;color:var(--text);font-family:"Microsoft YaHei UI","sans-serif";overflow:hidden}
body{display:flex;flex-direction:column;justify-content:center;padding:14px}
.stage{position:relative;width:100%;aspect-ratio:16/9;border-radius:18px;overflow:hidden;background:#000;box-shadow:0 20px 60px rgba(0,0,0,.55)}
video{position:absolute;inset:0;width:100%;height:100%;background:#000}
.error{position:absolute;inset:0;display:none;place-items:center;text-align:center;padding:24px;background:linear-gradient(135deg,#15151b,#09090c);color:var(--weak);line-height:1.7}
.bar{display:flex;gap:14px;align-items:center;justify-content:space-between;padding:16px 6px 4px}
.meta{min-width:0;flex:1}.title{font-size:18px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.artist{margin-top:4px;color:var(--weak);font-size:12px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
select{appearance:none;color:var(--text);background:rgba(255,255,255,.08);border:1px solid var(--line);border-radius:999px;padding:8px 30px 8px 12px;font:inherit;outline:none}
</style>
</head>
<body>
<div class="stage"><video id="video" controls autoplay playsinline preload="metadata"></video><div class="error" id="error"></div></div>
<div class="bar"><div class="meta"><div class="title" id="title"></div><div class="artist" id="artist"></div></div><select id="quality"></select></div>
<script id="payload" type="application/json">$payload</script>
<script>
const info=JSON.parse(document.getElementById('payload').textContent);
const video=document.getElementById('video'), quality=document.getElementById('quality'), error=document.getElementById('error');
document.getElementById('title').textContent=info.title||'MV';document.getElementById('artist').textContent=info.artist||'';
const variants=(info.variants||[]).filter(v=>v&&v.url);
variants.forEach((v,i)=>{const o=document.createElement('option');o.value=String(i);o.textContent=v.label||'默认';quality.appendChild(o)});
function play(i){const v=variants[Number(i)];if(!v)return;error.style.display='none';video.src=v.url;video.play().catch(()=>{})}
quality.addEventListener('change',()=>play(quality.value));
video.addEventListener('error',()=>{error.textContent='当前设备无法播放该视频，请切换清晰度后重试';error.style.display='grid'});
if(variants.length)play(0);else{error.textContent='该 MV 当前没有可用播放地址';error.style.display='grid'}
</script>
</body></html>
"""
  }
}

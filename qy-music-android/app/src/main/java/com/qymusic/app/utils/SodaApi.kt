package com.qymusic.app.utils

import com.qymusic.app.enums.MusicBridge
import com.qymusic.app.config.SPConfig
import com.qymusic.app.model.MusicModel
import com.qymusic.app.model.PlayInfo
import com.qymusic.app.model.PlatformAccount
import com.qymusic.app.model.PlayListModel
import java.io.IOException
import java.util.LinkedHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 汽水音乐的免签名播放接口。
 *
 * 搜索必须由 QY 服务端完成逐请求签名；歌曲详情、明文播放地址和歌词可以直接从
 * 汽水 H5 接口读取。播放前会校验流时长，避免把 30 秒试听误当成完整歌曲。
 */
object SodaApi {
  private const val APP_ID = "386088"
  private const val DETAIL_URL = "https://beta-luna.douyin.com/luna/h5/seo_track"
  private const val WEB_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
      "(KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
  private const val PASSPORT_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
      "(KHTML, like Gecko) SodaMusic/3.1.0 Chrome/136.0.7103.59 Safari/537.36"
  private const val PC_UA = "LunaPC/3.3.0(359450208)"
  private const val MAX_CACHE_SIZE = 8

  private val client = OkHttpClient.Builder()
    .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
    .readTimeout(35, java.util.concurrent.TimeUnit.SECONDS)
    .build()

  private val detailCache = object : LinkedHashMap<String, CachedDetail>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDetail>?): Boolean =
      size > MAX_CACHE_SIZE
  }

  private data class CachedDetail(val json: JSONObject, val fetchedAt: Long)

  private data class StreamCandidate(
    val url: String,
    val durationSeconds: Double,
    val bitrate: Long,
    val format: String,
    val encrypted: Boolean,
  )

  data class LoginChallenge(
    val token: String,
    val image: String,
    val expiresAt: Long,
  )

  data class LoginPoll(
    val status: String,
    val cookie: String = "",
    val message: String = "",
  )

  data class SmsCodeResult(
    val message: String = "",
  )

  data class SmsLoginResult(
    val cookie: String,
  )

  private data class LoginSession(
    val token: String,
    val image: String,
    val cookies: String,
    val expiresAt: Long,
  )

  private data class SmsLoginSession(
    val mobile: String,
    val cookies: String,
    val sentAt: Long,
  )

  @Volatile
  private var loginSession: LoginSession? = null

  @Volatile
  private var smsLoginSession: SmsLoginSession? = null

  suspend fun resolvePlayInfo(music: MusicModel, bridge: String): PlayInfo =
    withContext(Dispatchers.IO) {
      resolvePlayInfoBlocking(trackIdOf(music), music.duration, bridge)
    }

  suspend fun getLyricContent(music: MusicModel): String = withContext(Dispatchers.IO) {
    val detail = fetchDetail(trackIdOf(music))
    val seo = detail.optJSONObject("seo_track")
    val raw = seo?.optJSONObject("lyric")?.optString("content").orEmpty()
      .ifBlank { detail.optJSONObject("lyric")?.optString("content").orEmpty() }
    timedLyricToLrc(raw)
  }

  /**
   * 创建汽水官方扫码挑战。会话 Cookie 只保存在本机内存中，用于后续轮询。
   */
  suspend fun createLoginChallenge(): LoginChallenge = withContext(Dispatchers.IO) {
    val response = executeJsonRequest(
      url = "https://api.qishui.com/passport/web/get_qrcode/?$passportQuery" +
        "&next=${encode("https://api.qishui.com")}" +
        "&need_logo=false&need_short_url=false&is_frontier=true",
      userAgent = PASSPORT_UA,
    )
    val data = response.json.optJSONObject("data") ?: JSONObject()
    val token = firstString(data, "token")
    if (token.isBlank()) {
      throw IOException(
        response.json.optString("message").ifBlank { "汽水登录二维码创建失败" }
      )
    }
    val image = firstString(data, "qrcode")
    if (image.isBlank()) {
      throw IOException("汽水没有返回登录二维码")
    }
    val expiresAt = data.optLong("expire_time", 0L)
      .takeIf { it > 0L }
      ?.times(1000L)
      ?: System.currentTimeMillis() + 5 * 60_000L
    val challenge = LoginChallenge(
      token = token,
      image = image,
      expiresAt = expiresAt,
    )
    loginSession = LoginSession(token, image, response.cookies, expiresAt)
    challenge
  }

  suspend fun pollLogin(token: String): LoginPoll = withContext(Dispatchers.IO) {
    val session = loginSession?.takeIf { it.token == token }
      ?: return@withContext LoginPoll("failed", message = "登录会话不存在，请刷新二维码")
    if (session.expiresAt <= System.currentTimeMillis()) {
      return@withContext LoginPoll("expired", message = "二维码已过期")
    }
    val response = executeJsonRequest(
      url = "https://api.qishui.com/passport/web/check_qrconnect/?$passportQuery",
      userAgent = PASSPORT_UA,
      method = "POST",
      body = formQuery(
        "need_logo" to "false",
        "need_short_url" to "false",
        "is_frontier" to "true",
        "token" to token,
        "is_new_login" to "1",
        "next" to "https://api.qishui.com",
      ),
      contentType = "application/x-www-form-urlencoded",
      cookie = session.cookies,
    )
    val cookies = mergeCookies(session.cookies, response.setCookies)
    loginSession = session.copy(cookies = cookies)
    if (hasLoginCookie(cookies)) {
      return@withContext LoginPoll("success", cookie = cookies)
    }
    val body = response.json
    val data = body.optJSONObject("data") ?: JSONObject()
    val errorCode = data.optInt("error_code", 0)
    val accountFlow = firstString(data, "account_flow").lowercase()
    if (errorCode == 7) {
      return@withContext LoginPoll("waiting", message = "二维码请求冷却中")
    }
    if (errorCode == 2046 || accountFlow == "verify") {
      return@withContext LoginPoll(
        "verify",
        message = "汽水要求短信验证，请改用 Cookie 登录"
      )
    }
    val status = firstString(data, "status").lowercase()
    if (status == "expired") {
      return@withContext LoginPoll("expired", message = "二维码已过期")
    }
    if (status == "confirmed" || status == "scanned") {
      return@withContext LoginPoll("scanned", message = "已扫码，请在手机上确认")
    }
    LoginPoll("waiting")
  }

  fun isChineseMobile(value: String): Boolean =
    normalizeMobile(value).matches(Regex("""^1\d{10}$"""))

  /**
   * 汽水官方短信登录：先调用官方 send_code 接口，再在同一个 Cookie 会话里提交验证码。
   * 这里不读写用户 Cookie；验证状态只保存在进程内，10 分钟后自动失效。
   */
  suspend fun sendSmsLoginCode(mobile: String): SmsCodeResult =
    withContext(Dispatchers.IO) {
      val normalized = requireChineseMobile(mobile)
      val previous = smsLoginSession?.takeIf {
        it.mobile == normalized &&
          System.currentTimeMillis() - it.sentAt < SMS_SESSION_TTL_MS
      }
      val response = executeJsonRequest(
        url = "https://api.qishui.com/passport/web/send_code/?$smsPassportQuery",
        userAgent = PASSPORT_UA,
        method = "POST",
        body = formQuery(
          "mobile" to "+86 $normalized",
          "type" to "24",
        ),
        contentType = "application/x-www-form-urlencoded",
        cookie = previous?.cookies.orEmpty(),
      )
      val data = response.json.optJSONObject("data") ?: JSONObject()
      val message = firstString(data, "description")
        .ifBlank { firstString(response.json, "message") }
      if (!isPassportSuccess(response.json, data)) {
        throw IOException(message.ifBlank { "验证码发送失败" })
      }
      val cookies = mergeCookies(previous?.cookies.orEmpty(), response.setCookies)
      smsLoginSession = SmsLoginSession(
        mobile = normalized,
        cookies = cookies,
        sentAt = System.currentTimeMillis(),
      )
      SmsCodeResult(message = message.takeUnless { it.equals("success", true) }.orEmpty())
    }

  suspend fun loginWithSms(mobile: String, code: String): SmsLoginResult =
    withContext(Dispatchers.IO) {
      val normalized = requireChineseMobile(mobile)
      val session = smsLoginSession?.takeIf {
        it.mobile == normalized &&
          System.currentTimeMillis() - it.sentAt < SMS_SESSION_TTL_MS
      } ?: throw IOException("验证码会话已失效，请重新获取")
      val response = executeJsonRequest(
        url = "https://api.qishui.com/passport/web/sms_login/?$smsPassportQuery",
        userAgent = PASSPORT_UA,
        method = "POST",
        body = formQuery(
          "mobile" to "+86 $normalized",
          "code" to code.trim(),
        ),
        contentType = "application/x-www-form-urlencoded",
        cookie = session.cookies,
      )
      val cookies = mergeCookies(session.cookies, response.setCookies)
      if (hasLoginCookie(cookies)) {
        smsLoginSession = null
        return@withContext SmsLoginResult(cookies)
      }
      val data = response.json.optJSONObject("data") ?: JSONObject()
      val errorCode = data.optInt("error_code", 0)
      val message = firstString(data, "description")
        .ifBlank { firstString(response.json, "message") }
      throw IOException(
        when {
          errorCode == 2046 -> "汽水触发安全验证，请改用扫码或 Cookie 登录"
          message.isBlank() || message.equals("error", true) -> "验证码错误或已失效"
          else -> message
        }
      )
    }

  fun clearSmsLoginSession() {
    smsLoginSession = null
  }

  suspend fun fetchAccount(cookie: String): PlatformAccount = withContext(Dispatchers.IO) {
    if (!hasLoginCookie(cookie)) {
      throw IOException("Cookie 中缺少汽水登录态")
    }
    val body = fetchJsonWith(
      url = "https://api.qishui.com/luna/pc/me?${pcQuery()}",
      userAgent = PC_UA,
      cookie = cookie,
      pcHeaders = true,
    )
    val me = body.optJSONObject("my_info")
      ?: body.optJSONObject("data")?.optJSONObject("my_info")
      ?: JSONObject()
    val userId = firstString(me, "id", "user_id").toLongOrNull() ?: 0L
    if (userId <= 0L) {
      throw IOException("汽水登录状态已失效")
    }
    PlatformAccount(
      userId = userId,
      nickname = firstString(me, "nickname", "public_name")
        .ifBlank { "汽水用户 $userId" },
      avatarUrl = imageUrl(
        me.opt("larger_avatar_url")
          ?: me.opt("avatar_larger")
          ?: me.opt("avatar_url")
          ?: me.opt("avatar_thumb")
      ),
    )
  }

  suspend fun fetchUserPlaylists(cookie: String): List<PlayListModel> =
    withContext(Dispatchers.IO) {
      if (!hasLoginCookie(cookie)) {
        return@withContext emptyList()
      }
      val me = fetchJsonWith(
        url = "https://api.qishui.com/luna/pc/me?${pcQuery()}",
        userAgent = PC_UA,
        cookie = cookie,
        pcHeaders = true,
      )
      val info = me.optJSONObject("my_info")
        ?: me.optJSONObject("data")?.optJSONObject("my_info")
        ?: JSONObject()
      val userId = firstString(info, "id", "user_id")
      if (userId.isBlank()) {
        return@withContext emptyList()
      }
      val body = fetchJsonWith(
        url = "https://api.qishui.com/luna/pc/user/playlist?" +
          pcQuery("user_id" to userId, "cursor" to "", "count" to "100"),
        userAgent = PC_UA,
        cookie = cookie,
        pcHeaders = true,
      )
      val list = body.optJSONArray("playlists")
        ?: body.optJSONObject("data")?.optJSONArray("playlists")
        ?: JSONArray()
      buildList {
        for (index in 0 until list.length()) {
          val item = list.optJSONObject(index) ?: continue
          val id = firstString(item, "id").toLongOrNull() ?: continue
          val name = firstString(item, "title", "name")
          if (name.isBlank()) continue
          val cover = imageUrl(item.opt("url_cover"))
          add(
            PlayListModel(
              id = id,
              name = name,
              desc = firstString(item, "desc", "description"),
              img = cover,
              img700 = cover,
              total = item.optLong("count_tracks", 0L),
              userName = firstString(
                item.optJSONObject("owner"),
                "public_name",
                "nickname",
              ),
              source = "qs",
            )
          )
        }
      }
    }

  suspend fun fetchPlaylistInfo(
    cookie: String,
    id: Long,
    pageNo: Int,
    pageSize: Int,
  ): PlayListModel = withContext(Dispatchers.IO) {
    if (id <= 0L) throw IOException("汽水歌单 ID 无效")
    if (!hasLoginCookie(cookie)) throw IOException("请先登录汽水账号")
    val page = pageNo.coerceAtLeast(1)
    val size = pageSize.coerceIn(1, 100)
    val cursor = ((page - 1) * size).toString()
    val body = fetchJsonWith(
      url = "https://api.qishui.com/luna/pc/playlist/detail?" +
        pcQuery(
          "playlist_id" to id.toString(),
          "cursor" to cursor,
          "count" to size.toString(),
        ),
      userAgent = PC_UA,
      cookie = cookie,
      pcHeaders = true,
    )
    val data = body.optJSONObject("data")
    val meta = body.optJSONObject("playlist")
      ?: data?.optJSONObject("playlist")
      ?: JSONObject()
    val cover = imageUrl(meta.opt("url_cover"))
    val resources = body.optJSONArray("media_resources")
      ?: data?.optJSONArray("media_resources")
      ?: JSONArray()
    val songs = buildList {
      val seen = hashSetOf<String>()
      for (index in 0 until resources.length()) {
        val item = resources.optJSONObject(index) ?: continue
        val type = firstString(item, "type").lowercase()
        if (type.isNotBlank() && type != "track") continue
        val entity = item.optJSONObject("entity") ?: continue
        val track = entity.optJSONObject("track_wrapper")?.optJSONObject("track")
          ?: entity.optJSONObject("track")
          ?: continue
        val music = musicFromPlaylistTrack(track, cover) ?: continue
        if (seen.add(music.sourceId)) add(music)
      }
    }
    val owner = meta.optJSONObject("owner")
    val total = firstNumber(body, "total", "total_count").toLong().takeIf { it > 0L }
      ?: firstNumber(meta, "count_tracks").toLong().takeIf { it > 0L }
      ?: ((cursor.toLongOrNull() ?: 0L) + songs.size)
    PlayListModel(
      id = id,
      name = firstString(meta, "title", "name").ifBlank { "汽水歌单 $id" },
      desc = firstString(meta, "desc", "description"),
      img = cover,
      img700 = cover,
      total = total,
      uname = firstString(owner, "public_name", "nickname"),
      userName = firstString(owner, "public_name", "nickname"),
      source = "qs",
      musicList = songs,
    )
  }

  fun hasLoginCookie(cookie: String): Boolean =
    Regex("""(?:^|;\s*)(sessionid|sessionid_ss|sid_tt|sid_guard)=([^;]*)""")
      .find(cookie)
      ?.groupValues
      ?.getOrNull(2)
      ?.trim()
      ?.let { it.isNotEmpty() && it != "0" }
      ?: false

  /**
   * Media3 的 ResolvingDataSource 是同步入口，因此保留一个 Java 可调用的阻塞方法。
   */
  @JvmStatic
  @Throws(IOException::class)
  fun resolvePlayInfoBlocking(
    trackId: String,
    fallbackDurationMs: Long,
    bridge: String,
  ): PlayInfo {
    val id = trackId.trim()
    if (id.isEmpty()) {
      throw IOException("汽水歌曲缺少 ID")
    }
    val detail = fetchDetail(id)
    val fullDuration = trackDurationSeconds(detail).takeIf { it > 0.0 }
      ?: normalizeSeconds(fallbackDurationMs.toDouble())
    val player = detail.optJSONObject("track_player")
    val candidates = mutableListOf<StreamCandidate>()

    player?.opt("video_model")?.let {
      collectStreams(it, fullDuration, candidates, 0)
    }

    if (candidates.none { !it.encrypted && it.url.isNotBlank() }) {
      val playerInfoUrl = player?.optString("url_player_info").orEmpty()
      if (playerInfoUrl.isNotBlank()) {
        runCatching { fetchJson(playerInfoUrl) }
          .getOrNull()
          ?.let { collectStreams(it, fullDuration, candidates, 0) }
      }
    }

    val encryptedOnly = candidates.isNotEmpty() && candidates.all { it.encrypted }
    val plain = candidates.filter { !it.encrypted && it.url.isNotBlank() }
    if (plain.isEmpty()) {
      throw IOException(
        if (encryptedOnly) {
          "该汽水歌曲使用版权加密流，当前版本无法直接播放"
        } else {
          "汽水没有返回可播放音源"
        }
      )
    }

    val selected = selectStream(plain, bridge)
    val streamDuration = selected.durationSeconds.takeIf { it > 0.0 } ?: fullDuration
    if (fullDuration > 0.0 && streamDuration > 0.0 && streamDuration + 5.0 < fullDuration) {
      throw IOException(
        "该汽水歌曲仅提供 ${streamDuration.toInt()} 秒试听，需要汽水会员权益才能播放完整版"
      )
    }

    return PlayInfo(
      bitrate = selected.bitrate.toInt(),
      duration = streamDuration.toInt().coerceAtLeast(0),
      format = selected.format,
      musicId = id.toLongOrNull() ?: 0L,
      source = "qs",
      url = secureUrl(selected.url),
    )
  }

  private fun trackIdOf(music: MusicModel): String =
    music.sourceId.trim().ifEmpty {
      music.id.takeIf { it > 0L }?.toString().orEmpty()
    }

  private fun fetchDetail(trackId: String): JSONObject {
    return synchronized(detailCache) {
      detailCache[trackId]?.takeIf {
        System.currentTimeMillis() - it.fetchedAt < 10 * 60 * 1000L
      }?.json
    } ?: fetchJson(
      "$DETAIL_URL?track_id=${java.net.URLEncoder.encode(trackId, Charsets.UTF_8.name())}" +
        "&device_platform=web"
    ).also { json ->
      synchronized(detailCache) {
        detailCache[trackId] = CachedDetail(json, System.currentTimeMillis())
      }
    }
  }

  private fun fetchJson(url: String): JSONObject {
    val cookie = if (
      url.contains("api.qishui.com") || url.contains("beta-luna.douyin.com")
    ) {
      SPConfig.sodaCookie()
    } else {
      ""
    }
    return fetchJsonWith(url, WEB_UA, cookie)
  }

  private fun fetchJsonWith(
    url: String,
    userAgent: String,
    cookie: String = "",
    pcHeaders: Boolean = false,
  ): JSONObject {
    return executeJsonRequest(
      url = url,
      userAgent = userAgent,
      cookie = cookie,
      pcHeaders = pcHeaders,
    ).json
  }

  private data class JsonResponse(
    val json: JSONObject,
    val cookies: String,
    val setCookies: List<String>,
  )

  private fun executeJsonRequest(
    url: String,
    userAgent: String,
    cookie: String = "",
    pcHeaders: Boolean = false,
    method: String = "GET",
    body: String? = null,
    contentType: String? = null,
  ): JsonResponse {
    val request = Request.Builder()
      .url(secureUrl(url))
      .header("User-Agent", userAgent)
      .header("Accept", "application/json")
      .apply {
        if (cookie.isNotBlank()) header("Cookie", cookie)
        if (!contentType.isNullOrBlank()) header("Content-Type", contentType)
        if (pcHeaders) {
          header("x-luna-background-type", "foreground")
          header("x-luna-is-background-req", "0")
          header("x-luna-is-local-user", "1")
        }
        when (method) {
          "POST" -> post(
            body.orEmpty().toRequestBody(
              (contentType ?: "application/octet-stream").toMediaTypeOrNull()
            )
          )
        }
      }
      .build()
    client.newCall(request).execute().use { response ->
      val responseBody = response.body?.string().orEmpty()
      if (!response.isSuccessful) {
        throw IOException("汽水接口返回 HTTP ${response.code}")
      }
      if (responseBody.isBlank()) {
        throw IOException("汽水接口返回空数据")
      }
      val json = try {
        JSONObject(responseBody)
      } catch (error: Exception) {
        throw IOException("汽水接口数据格式错误", error)
      }
      val setCookies = response.headers.values("Set-Cookie")
      return JsonResponse(
        json = json,
        cookies = mergeCookies(cookie, setCookies),
        setCookies = setCookies,
      )
    }
  }

  private fun mergeCookies(base: String, setCookies: List<String>): String {
    val merged = LinkedHashMap<String, String>()
    base.split(';').forEach { part ->
      val index = part.indexOf('=')
      if (index > 0) {
        merged[part.substring(0, index).trim()] = part.substring(index + 1).trim()
      }
    }
    setCookies.forEach { header ->
      val pair = header.substringBefore(';')
      val index = pair.indexOf('=')
      if (index > 0) {
        val name = pair.substring(0, index).trim()
        val value = pair.substring(index + 1).trim()
        if (value.isEmpty() && header.contains("Max-Age=0", ignoreCase = true)) {
          merged.remove(name)
        } else {
          merged[name] = value
        }
      }
    }
    return merged.entries.joinToString("; ") { (name, value) -> "$name=$value" }
  }

  private fun collectStreams(
    value: Any?,
    inheritedDuration: Double,
    output: MutableList<StreamCandidate>,
    depth: Int,
  ) {
    if (value == null || depth > 18) return
    when (value) {
      is JSONObject -> {
        val ownDuration = normalizeSeconds(
          firstNumber(value, "video_duration", "duration", "Duration", "videoDuration")
        )
        val duration = ownDuration.takeIf { it > 0.0 } ?: inheritedDuration
        val url = firstString(
          value,
          "main_url",
          "MainPlayURL",
          "mainPlayURL",
          "main_play_url",
          "backup_url",
          "BackupPlayURL",
          "PlayUrl",
          "play_url",
          "url",
        )
        if (url.isNotBlank()) {
          val playAuth = firstString(value, "play_auth", "PlayAuth", "auth")
          val meta = value.optJSONObject("video_meta") ?: value.optJSONObject("VideoMeta")
          val bitrate = firstNumber(
            meta,
            "real_bitrate",
            "bitrate",
            "br",
          ).toLong().takeIf { it > 0L }
            ?: firstNumber(value, "bitrate", "br", "real_bitrate").toLong()
          val format = firstString(
            meta,
            "vtype",
            "format",
            "mime_type",
          ).ifBlank { firstString(value, "format", "mime_type", "type") }
          output += StreamCandidate(
            url = secureUrl(url),
            durationSeconds = duration,
            bitrate = bitrate,
            format = normalizeFormat(format, url),
            encrypted = playAuth.isNotBlank(),
          )
        }

        val keys = value.keys()
        while (keys.hasNext()) {
          val child = value.opt(keys.next())
          if (child is JSONObject || child is JSONArray || child is String) {
            collectStreams(child, duration, output, depth + 1)
          }
        }
      }

      is JSONArray -> {
        for (index in 0 until value.length()) {
          collectStreams(value.opt(index), inheritedDuration, output, depth + 1)
        }
      }

      is String -> {
        val text = value.trim()
        if (text.startsWith("{") || text.startsWith("[")) {
          runCatching { JSONObject(text) }
            .getOrNull()
            ?.let { collectStreams(it, inheritedDuration, output, depth + 1) }
            ?: runCatching { JSONArray(text) }
              .getOrNull()
              ?.let { collectStreams(it, inheritedDuration, output, depth + 1) }
        }
      }
    }
  }

  private fun selectStream(candidates: List<StreamCandidate>, bridge: String): StreamCandidate {
    val sorted = candidates.sortedByDescending { it.bitrate }
    return when {
      bridge == MusicBridge.MP3_128K.level -> sorted.minByOrNull { it.bitrate } ?: sorted.first()
      bridge == MusicBridge.MP3_320K.level ->
        sorted.firstOrNull { it.bitrate in 192_000L..384_000L } ?: sorted.first()
      else -> sorted.first()
    }
  }

  private fun trackDurationSeconds(detail: JSONObject): Double {
    val seo = detail.optJSONObject("seo_track")
    val track = seo?.optJSONObject("track") ?: detail.optJSONObject("track")
    return normalizeSeconds(firstNumber(track, "duration"))
  }

  private fun normalizeSeconds(value: Double): Double =
    if (value > 1_000.0) value / 1_000.0 else value

  private fun normalizeFormat(format: String, url: String): String {
    val value = "$format $url".lowercase()
    return when {
      "flac" in value -> "flac"
      "mp3" in value -> "mp3"
      else -> "m4a"
    }
  }

  private fun firstString(json: JSONObject?, vararg keys: String): String {
    if (json == null) return ""
    for (key in keys) {
      val value = json.opt(key)
      if (value != null && value != JSONObject.NULL) {
        val text = value.toString().trim()
        if (text.isNotEmpty() && text != "null") return text
      }
    }
    return ""
  }

  private fun firstNumber(json: JSONObject?, vararg keys: String): Double {
    if (json == null) return 0.0
    for (key in keys) {
      val value = json.opt(key)
      val number = when (value) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull() ?: 0.0
        else -> 0.0
      }
      if (number > 0.0) return number
    }
    return 0.0
  }

  private fun musicFromPlaylistTrack(track: JSONObject, fallbackCover: String): MusicModel? {
    val sourceId = firstString(track, "id")
    val name = firstString(track, "name", "title")
    val id = sourceId.toLongOrNull() ?: return null
    if (id <= 0L || name.isBlank()) return null
    val artists = track.optJSONArray("artists")
    val artist = buildList {
      if (artists != null) {
        for (index in 0 until artists.length()) {
          firstString(artists.optJSONObject(index), "name")
            .takeIf { it.isNotBlank() }
            ?.let(::add)
        }
      }
    }.joinToString(" / ")
    val album = track.optJSONObject("album")
    val cover = imageUrl(album?.opt("url_cover")).ifBlank { fallbackCover }
    val duration = normalizeSeconds(firstNumber(track, "duration")).toLong()
    return MusicModel(
      id = id,
      source = "qs",
      sourceId = sourceId,
      name = name,
      fullName = name,
      artist = artist,
      album = firstString(album, "name"),
      pic = cover,
      pic120 = cover,
      albumPic = cover,
      duration = duration,
      hasLossless = false,
      hasMv = 0,
    )
  }

  private fun imageUrl(value: Any?): String {
    if (value == null || value == JSONObject.NULL) return ""
    if (value is String) {
      val text = value.trim()
      return if (text.startsWith("http") || text.startsWith("//")) secureUrl(text) else ""
    }
    val image = value as? JSONObject ?: return ""
    val direct = firstString(image, "url", "avatar_url")
    if (direct.startsWith("http") || direct.startsWith("//")) {
      return secureUrl(direct)
    }
    val urls = image.optJSONArray("urls")
    if (urls != null && urls.length() > 0) {
      val first = urls.optString(0).trim()
      if (first.startsWith("http") || first.startsWith("//")) return secureUrl(first)
    }
    val uri = firstString(image, "uri")
    val prefix = firstString(image, "template_prefix")
    if (uri.isNotBlank() && prefix.isNotBlank()) {
      return "https://p3-luna.douyinpic.com/img/$uri~$prefix-resize:200:200.png"
    }
    return direct.takeIf { it.isNotBlank() }?.let(::secureUrl).orEmpty()
  }

  private val passportQuery: String
    get() {
      val now = System.currentTimeMillis().toString()
      val next = (System.currentTimeMillis() + 1L).toString()
      return formQuery(
        "passport_jssdk_version" to "2.4.13",
        "passport_jssdk_type" to "normal",
        "is_from_ttaccountsdk" to "1",
        "aid" to APP_ID,
        "language" to "zh",
        "is_new_login" to "1",
        "is_from_iesaccountsaas" to "1",
        "device_id" to now,
        "install_id" to next,
        "did" to now,
        "iid" to next,
        "device_platform" to "PC",
        "version_code" to "3.3.0",
        "account_sdk_source" to "web",
        "p_js_v" to "2.4.13",
        "p_js_t" to "pro",
        "p_zt" to "3.3.5",
        "p_ver" to "1.0.29",
        "request_host" to "app://resources",
        "p_bd" to "1.0.0.41",
      )
    }

  private val smsPassportQuery: String
    get() {
      val now = System.currentTimeMillis().toString()
      val next = (System.currentTimeMillis() + 1L).toString()
      return formQuery(
        "passport_jssdk_version" to "3.0.29",
        "passport_jssdk_type" to "normal",
        "account_sdk_source" to "web",
        "is_from_ttaccountsdk" to "1",
        "aid" to APP_ID,
        "language" to "zh",
        "is_new_login" to "1",
        "is_from_iesaccountsaas" to "1",
        "device_id" to now,
        "install_id" to next,
        "did" to now,
        "iid" to next,
        "device_platform" to "PC",
        "version_code" to "2.1.0",
      )
    }

  private fun pcQuery(vararg extra: Pair<String, String>): String {
    val now = System.currentTimeMillis()
    val values = linkedMapOf(
      "aid" to APP_ID,
      "app_name" to "luna_pc",
      "region" to "cn",
      "geo_region" to "cn",
      "os_region" to "cn",
      "device_id" to now.toString(),
      "iid" to (now + 1L).toString(),
      "version_name" to "3.3.0",
      "version_code" to "30030000",
      "channel" to "official",
      "ac" to "wifi",
      "tz_name" to "Asia/Shanghai",
      "device_platform" to "windows",
      "device_type" to "Windows",
      "os_version" to "Windows 11",
      "fp" to now.toString(),
    )
    extra.forEach { (key, value) -> values[key] = value }
    return formQuery(*values.map { it.key to it.value }.toTypedArray())
  }

  private fun formQuery(vararg values: Pair<String, String>): String =
    values.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }

  private fun requireChineseMobile(value: String): String {
    val mobile = normalizeMobile(value)
    if (!mobile.matches(Regex("""^1\d{10}$"""))) {
      throw IOException("请输入正确的手机号")
    }
    return mobile
  }

  private fun normalizeMobile(value: String): String =
    value.filter(Char::isDigit).takeLast(11)

  private fun isPassportSuccess(body: JSONObject, data: JSONObject): Boolean {
    val errorCode = data.optInt("error_code", 0)
    val description = firstString(data, "description")
    val message = firstString(body, "message").lowercase()
    return errorCode == 0 &&
      description.isBlank() &&
      (message.isBlank() || message == "success" || message == "ok")
  }

  private fun encode(value: String): String =
    java.net.URLEncoder.encode(value, Charsets.UTF_8.name())

  private fun secureUrl(value: String): String {
    val url = value.trim()
    return when {
      url.startsWith("//") -> "https:$url"
      url.startsWith("http://") -> "https://${url.substring(7)}"
      else -> url
    }
  }

  private fun timedLyricToLrc(raw: String): String {
    val lines = mutableListOf<String>()
    raw.lineSequence().forEach { source ->
      val match = Regex("""^\[(\d+),(\d+)](.*)$""").matchEntire(source.trim()) ?: return@forEach
      val start = match.groupValues[1].toLongOrNull() ?: return@forEach
      val content = match.groupValues[3].replace(Regex("""<[^>]+>"""), "").trim()
      val minutes = start / 60_000
      val seconds = (start % 60_000) / 1_000
      val centiseconds = (start % 1_000) / 10
      lines += "[%02d:%02d.%02d]%s".format(minutes, seconds, centiseconds, content)
    }
    return lines.joinToString("\n")
  }

  private const val SMS_SESSION_TTL_MS = 10 * 60_000L
}

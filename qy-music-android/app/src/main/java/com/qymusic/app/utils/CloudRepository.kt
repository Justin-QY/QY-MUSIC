package com.qymusic.app.utils

import com.drake.net.Get
import com.drake.net.Post
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import com.qymusic.app.model.ArtistModel
import com.qymusic.app.model.MusicModel
import com.qymusic.app.model.Page
import com.qymusic.app.model.PlayListModel
import com.qymusic.app.ui.activity.PlatformLoginActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * 云端数据统一入口。
 *
 * 云端页预览、「查看全部」、启动页预取都走这里，保证：
 * 1. 5 分钟缓存有效期内不重复请求；
 * 2. 同一份数据正在请求时，其它调用方复用同一个 Deferred，不再发第二遍；
 * 3. 列表始终按「完整数据」拉取并写入缓存，预览页只取前几条展示，
 *    避免预览页用 30 条结果覆盖「查看全部」的完整缓存。
 */
object CloudRepository {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val inFlight = mutableMapOf<String, Deferred<*>>()
    private val generations = mutableMapOf<String, Long>()

    // ------------------------------------------------------------------ 对外

    suspend fun liked(platform: String): List<MusicModel> {
        if (platform == PlatformLoginActivity.PLATFORM_SODA) {
            return emptyList()
        }
        val cookie = cookieOf(platform)
        val uid = uidOf(platform)
        val key = CloudDataCache.likedKey(platform, cookie)
        if (CloudDataCache.isFresh(key)) {
            CloudDataCache.get<MusicModel>(key)?.let { return it }
        }
        return shared(key) { fetchLiked(platform, cookie, uid) }.await()
    }

    suspend fun playlists(platform: String): List<PlayListModel> {
        val cookie = cookieOf(platform)
        val uid = uidOf(platform)
        val key = CloudDataCache.playlistsKey(platform, cookie)
        if (CloudDataCache.isFresh(key)) {
            CloudDataCache.get<PlayListModel>(key)?.let { return withPlaylistSource(it, platform) }
        }
        return withPlaylistSource(
            shared(key) { fetchPlaylists(platform, cookie, uid) }.await(),
            platform,
        )
    }

    suspend fun artists(platform: String): List<ArtistModel> {
        if (platform == PlatformLoginActivity.PLATFORM_SODA) {
            return emptyList()
        }
        val cookie = cookieOf(platform)
        val key = CloudDataCache.artistsKey(platform, cookie)
        if (CloudDataCache.isFresh(key)) {
            CloudDataCache.get<ArtistModel>(key)?.let { return it }
        }
        return shared(key) { fetchArtists(cookie) }.await()
    }

    suspend fun daily(): List<PlayListModel> {
        val key = CloudDataCache.DAILY_KEY
        val url = Api.catalog(Api.PLAYLIST_RECOMMEND)
        if (CloudDataCache.isFresh(key)) {
            CloudDataCache.get<PlayListModel>(key)?.let { return it }
        }
        return shared(key) { fetchDaily(url) }.await()
    }

    private data class AlbumEntry(val identity: String, val at: Long, val shelf: com.qymusic.app.model.UserAlbumShelf)
    private val albumCache = mutableMapOf<String, AlbumEntry>()

    fun cachedAlbums(platform: String): com.qymusic.app.model.UserAlbumShelf? = synchronized(albumCache) {
        albumCache[platform]?.takeIf { it.identity == albumIdentity(platform) }?.shelf
    }

    /** 收藏 / 已购专辑：按平台账号隔离缓存，账号变化后旧结果不会回填。 */
    suspend fun albums(platform: String, force: Boolean = false): com.qymusic.app.model.UserAlbumShelf {
        if (platform == PlatformLoginActivity.PLATFORM_SODA) {
            return com.qymusic.app.model.UserAlbumShelf(
                status = "unavailable",
                message = "汽水暂不提供专辑读取",
            )
        }
        val identity = albumIdentity(platform)
        synchronized(albumCache) {
            albumCache[platform]?.takeIf { !force && it.identity == identity && android.os.SystemClock.elapsedRealtime() - it.at < 5 * 60_000L }
                ?.let { return it.shelf }
        }
        val cookie = cookieOf(platform)
        val uid = if (platform == PlatformLoginActivity.PLATFORM_QQ) SPConfig.qqUin().trimStart('o', 'O', '0').toLongOrNull() ?: 0L else uidOf(platform)
        val path = when (platform) {
            PlatformLoginActivity.PLATFORM_QQ -> Api.QQ_ALBUMS
            PlatformLoginActivity.PLATFORM_KUGOU -> Api.KUGOU_ALBUMS
            else -> Api.NETEASE_ALBUMS
        }
        val shelf = kotlinx.coroutines.coroutineScope {
            Post<com.qymusic.app.model.UserAlbumShelf>(path) {
                json("cookie" to cookie, "userId" to uid)
            }.await()
        }
        if (identity == albumIdentity(platform) && shelf.status != "expired") synchronized(albumCache) {
            albumCache[platform] = AlbumEntry(identity, android.os.SystemClock.elapsedRealtime(), shelf)
        }
        return shelf
    }

    suspend fun albumDetail(album: com.qymusic.app.model.UserAlbum): com.qymusic.app.model.UserAlbumDetail =
        kotlinx.coroutines.coroutineScope {
            Get<com.qymusic.app.model.UserAlbumDetail>(Api.ALBUM_DETAIL) {
                addQuery("platform", album.platform)
                addQuery("id", album.id)
            }.await()
        }

    private fun albumIdentity(platform: String) = "$platform:${uidOf(platform)}:${cookieOf(platform).hashCode()}"

    /** 退出登录 / 换账号：清缓存并取消还在跑的请求，避免旧账号数据回填 */
    fun clearPlatform(platform: String) {
        CloudDataCache.clearPlatform(platform)
        synchronized(albumCache) { albumCache.remove(platform) }
        val keys = listOf(
            CloudDataCache.likedKey(platform),
            CloudDataCache.playlistsKey(platform),
            CloudDataCache.artistsKey(platform),
        )
        synchronized(lock) {
            keys.forEach { key ->
                generations[key] = (generations[key] ?: 0L) + 1L
                inFlight.remove(key)?.cancel()
            }
        }
    }

    // ------------------------------------------------------------------ 合并并发请求

    @Suppress("UNCHECKED_CAST")
    private fun <T> shared(
        key: String,
        request: suspend CoroutineScope.() -> List<T>,
    ): Deferred<List<T>> =
        synchronized(lock) {
            inFlight[key]?.let { return@synchronized it as Deferred<List<T>> }
            val generation = generations[key] ?: 0L
            val deferred = ioScope.async {
                val result = request()
                // 空列表不写缓存，下次还能重新拉
                synchronized(lock) {
                    if (result.isNotEmpty() && generation == (generations[key] ?: 0L)) CloudDataCache.put(key, result)
                }
                result
            }
            inFlight[key] = deferred
            deferred.invokeOnCompletion {
                synchronized(lock) {
                    if (inFlight[key] === deferred) {
                        inFlight.remove(key)
                    }
                }
            }
            deferred
        }

    // ------------------------------------------------------------------ 请求

    private suspend fun CoroutineScope.fetchLiked(platform: String, cookie: String, uid: Long): List<MusicModel> {
        val isNetease = platform == PlatformLoginActivity.PLATFORM_NETEASE
        val url = when (platform) {
            PlatformLoginActivity.PLATFORM_QQ -> Api.QQ_LIKED
            PlatformLoginActivity.PLATFORM_KUGOU -> Api.KUGOU_LIKED
            else -> Api.NETEASE_LIKED
        }
        return Get<List<MusicModel>>(url) {
            addQuery("cookie", cookie)
            if (isNetease) {
                addQuery("uid", uid)
                addQuery("pageNo", 1)
                addQuery("pageSize", FULL_LIMIT)
            } else {
                addQuery("limit", FULL_LIMIT)
            }
        }.await()
    }

    private suspend fun CoroutineScope.fetchPlaylists(platform: String, cookie: String, uid: Long): List<PlayListModel> {
        if (platform == PlatformLoginActivity.PLATFORM_SODA) {
            return SodaApi.fetchUserPlaylists(cookie)
        }
        val isNetease = platform == PlatformLoginActivity.PLATFORM_NETEASE
        val url = when (platform) {
            PlatformLoginActivity.PLATFORM_QQ -> Api.QQ_PLAYLISTS
            PlatformLoginActivity.PLATFORM_KUGOU -> Api.KUGOU_PLAYLISTS
            else -> Api.NETEASE_PLAYLISTS
        }
        return Get<List<PlayListModel>>(url) {
            addQuery("cookie", cookie)
            if (isNetease) {
                addQuery("uid", uid)
            }
        }.await()
    }

    private suspend fun CoroutineScope.fetchArtists(cookie: String): List<ArtistModel> =
        Get<List<ArtistModel>>(Api.NETEASE_ARTISTS) {
            addQuery("cookie", cookie)
        }.await()

    private suspend fun CoroutineScope.fetchDaily(url: String): List<PlayListModel> =
        Get<Page<PlayListModel>>(url) {
            addQuery("id", "rcm")
        }.await().data.map {
            if (it.source.isBlank()) it.copy(source = SPConfig.catalogSource()) else it
        }

    private fun withPlaylistSource(
        playlists: List<PlayListModel>,
        platform: String,
    ): List<PlayListModel> {
        val source = SPConfig.catalogSourceOf(platform)
        return playlists.map { if (it.source.isBlank()) it.copy(source = source) else it }
    }

    private fun cookieOf(p: String): String = when (p) {
        PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqCookie()
        PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouCookie()
        PlatformLoginActivity.PLATFORM_SODA -> SPConfig.sodaCookie()
        else -> SPConfig.neteaseCookie()
    }

    private fun uidOf(p: String): Long = when (p) {
        PlatformLoginActivity.PLATFORM_QQ -> SPConfig.qqUin().toLongOrNull() ?: 0L
        PlatformLoginActivity.PLATFORM_KUGOU -> SPConfig.kugouUid()
        PlatformLoginActivity.PLATFORM_SODA -> SPConfig.sodaUid()
        else -> SPConfig.neteaseUid()
    }

    /** 与「查看全部」一致的上限，预览页也从这份缓存里截取 */
    private const val FULL_LIMIT = 300
}

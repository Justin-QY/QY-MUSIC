package com.qymusic.app.sync

import com.qymusic.app.model.MusicModel
import kotlinx.serialization.Serializable

/**
 * 跨设备同步用的歌曲信息。
 *
 * 只同步 ID 和元信息，播放地址由每台设备自己向服务端解析。
 */
@Serializable
data class SyncTrack(
  val id: Long? = null,
  val source: String? = null,
  val sourceId: String? = null,
  val name: String? = null,
  val artist: String? = null,
  val album: String? = null,
  val duration: Long? = null,
  val pic: String? = null,
  val albumId: Long? = null,
  val artistId: Long? = null,
  val hasMv: Boolean? = null,
  val mvId: String? = null,
) {
  fun toMusicModel(): MusicModel = MusicModel(
    id = id ?: 0L,
    source = source ?: "wy",
    sourceId = sourceId.orEmpty(),
    name = name.orEmpty(),
    artist = artist.orEmpty(),
    album = album.orEmpty(),
    duration = duration ?: 0L,
    pic = pic.orEmpty(),
    albumId = albumId ?: 0L,
    artistId = artistId ?: 0L,
    hasMv = if (hasMv == true) 1 else 0,
    mvId = mvId.orEmpty(),
  )

  companion object {
    fun from(model: MusicModel): SyncTrack = SyncTrack(
      id = model.id,
      source = model.source,
      sourceId = model.sourceId,
      name = model.name,
      artist = model.artist,
      album = model.album,
      duration = model.duration,
      pic = model.pic,
      albumId = model.albumId,
      artistId = model.artistId,
      hasMv = model.hasMv > 0,
      mvId = model.mvId,
    )
  }
}

@Serializable
data class SyncState(
  val sessionId: String = "",
  val code: String = "",
  val activeDeviceId: String? = null,
  val version: Long = 0,
  val commandVersion: Long = 0,
  val queueVersion: Long = 0,
  val queueSize: Int = 0,
  val playing: Boolean = false,
  val positionMs: Long = 0,
  val updatedAt: Long = 0,
  val index: Int = 0,
  val track: SyncTrack? = null,
)

@Serializable
data class SyncDevice(
  val id: String = "",
  val name: String = "",
  val platform: String = "",
  val active: Boolean = false,
  val lastSeen: Long = 0,
)

@Serializable
data class SyncSnapshot(
  val state: SyncState = SyncState(),
  val devices: List<SyncDevice> = emptyList(),
  val serverTime: Long = 0,
  val deviceId: String? = null,
  val token: String? = null,
)

@Serializable
data class SyncQueue(
  val version: Long = 0,
  val index: Int = 0,
  val queue: List<SyncTrack> = emptyList(),
)

/** 请求体：创建 / 加入 / 命令 / 上报共用 */
@Serializable
data class SyncRequest(
  val appliedCommandVersion: Long? = null,
  val sessionId: String? = null,
  val deviceId: String? = null,
  val deviceName: String? = null,
  val platform: String? = null,
  val code: String? = null,
  val type: String? = null,
  val positionMs: Long? = null,
  val index: Int? = null,
  val playing: Boolean? = null,
  val targetDeviceId: String? = null,
  val track: SyncTrack? = null,
  val queue: List<SyncTrack>? = null,
)

/** 规范化用户自定义设备名称；空名称和超长名称返回 null。 */
internal fun normalizeDeviceName(value: String): String? {
  val normalized = value
    .filterNot { it.isISOControl() }
    .replace(Regex("\\s+"), " ")
    .trim()
  return normalized.takeIf {
    it.isNotEmpty() && it.codePointCount(0, it.length) <= 40
  }
}

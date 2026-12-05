package com.qymusic.app.sync

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** JSONObject.wrap 不支持 Kotlin 歌曲对象，必须使用类型化序列化器。 */
object SyncJson {
  val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
  fun request(value: SyncRequest): String = codec.encodeToString(value)
}

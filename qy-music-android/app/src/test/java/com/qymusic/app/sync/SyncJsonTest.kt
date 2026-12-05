package com.qymusic.app.sync

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SyncJsonTest {
  @Test fun reportSerializesNestedTracksInsteadOfNull() {
    val song = SyncTrack(id = 123, source = "qq", sourceId = "mid-123", name = "测试歌曲", artist = "歌手", pic = "https://example.com/cover.jpg")
    val body = SyncJson.codec.parseToJsonElement(SyncJson.request(SyncRequest(
      sessionId = "session", deviceId = "phone", index = 29, track = song,
      queue = List(30) { song.copy(id = it.toLong()) }, playing = true, appliedCommandVersion = 9,
    ))).jsonObject
    assertEquals("测试歌曲", body.getValue("track").jsonObject.getValue("name").jsonPrimitive.content)
    assertEquals(30, body.getValue("queue").jsonArray.size)
    assertTrue(body.getValue("queue").jsonArray.all { it is JsonObject })
    assertEquals("mid-123", body.getValue("queue").jsonArray[0].jsonObject.getValue("sourceId").jsonPrimitive.content)
    assertEquals(29, body.getValue("index").jsonPrimitive.int)
    assertEquals(9, body.getValue("appliedCommandVersion").jsonPrimitive.int)
  }
}

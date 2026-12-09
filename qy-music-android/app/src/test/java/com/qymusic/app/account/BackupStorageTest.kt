package com.qymusic.app.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.qymusic.app.utils.json
import kotlinx.serialization.decodeFromString

class BackupStorageTest {
  @Test
  fun localBackupRoundTripIncludesPlatformCredentials() {
    val payload = BackupPayload(
      schema = 2,
      scripts = listOf(BackupScript("custom.js", "module.exports = {}")),
      credentials = listOf(
        CredentialDto(platform = "wy", cookie = "MUSIC_U=test", uid = "42", nickname = "网易云"),
        CredentialDto(platform = "qq", cookie = "uin=42; qm_keyst=test", uid = "42", nickname = "QQ"),
      ),
    )

    val encrypted = BackupRepository.encrypt(payload, "12345678".toCharArray())
    val restored = try {
      BackupRepository.decrypt(encrypted, "12345678".toCharArray())
    } finally {
      encrypted.fill(0)
    }

    assertEquals(2, restored.schema)
    assertEquals("custom.js", restored.scripts.single().name)
    assertEquals(listOf("wy", "qq"), restored.credentials.map { it.platform })
    assertEquals("MUSIC_U=test", restored.credentials.first().cookie)
  }

  @Test
  fun oldBackupWithRemovedThirdPartyKeyStillLoads() {
    val payload = json.decodeFromString<BackupPayload>(
      """
      {
        "schema": 2,
        "scripts": [{"name":"custom.js","content":"module.exports = {}"}],
        "thirdPartyKey": "legacy-secret",
        "credentials": []
      }
      """.trimIndent(),
    )

    assertEquals(2, payload.schema)
    assertEquals("custom.js", payload.scripts.single().name)
    BackupRepository.validate(payload)
  }

  @Test
  fun cloudCopyKeepsServerCompatibleSchemaWithoutCookies() {
    val cloud = BackupPayload(
      schema = 2,
      scripts = listOf(BackupScript("custom.js", "module.exports = {}")),
      credentials = listOf(CredentialDto(platform = "wy", cookie = "MUSIC_U=test")),
    ).cloudCopy()

    assertEquals(1, cloud.schema)
    assertTrue(cloud.credentials.isEmpty())
    BackupRepository.validate(cloud)
  }
}

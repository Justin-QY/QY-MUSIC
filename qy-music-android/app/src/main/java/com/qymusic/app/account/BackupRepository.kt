package com.qymusic.app.account

import android.content.Context
import com.drake.net.Get
import com.drake.net.Post
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import com.qymusic.app.utils.LxLocalScriptStore
import com.qymusic.app.utils.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@Serializable data class BackupScript(val name: String, val content: String)
@Serializable data class BackupPayload(
  val schema: Int = 1,
  val scripts: List<BackupScript> = emptyList(),
  val thirdPartyKey: String = "",
  val credentials: List<CredentialDto> = emptyList(),
) {
  /** 云端脚本备份接口仍使用 schema 1；平台 Cookie 通过凭据接口单独保存。 */
  fun cloudCopy(): BackupPayload = copy(schema = 1, credentials = emptyList())
}
@Serializable data class BackupSnapshot(val version: Long = 0, val updatedAt: Long = 0, val scriptCount: Int = 0, val hasKey: Boolean = false, val payload: BackupPayload? = null)
@Serializable data class LoginDevice(val id: String = "", val deviceId: String = "", val name: String = "", val platform: String = "", val createdAt: Long = 0, val lastSeen: Long = 0, val current: Boolean = false)

object BackupRepository {
  const val MAX_BYTES = 6 * 1024 * 1024
  private const val LOCAL_SCHEMA = 2
  private const val CLOUD_SCHEMA = 1
  private val CREDENTIAL_PLATFORMS = setOf("wy", "qq", "kg")

  suspend fun snapshot(context: Context): BackupPayload = withContext(Dispatchers.IO) {
    BackupPayload(
      schema = LOCAL_SCHEMA,
      scripts = LxLocalScriptStore.list(context).map {
        BackupScript(it.fileName, LxLocalScriptStore.read(context, it.fileName) ?: error("脚本读取失败"))
      },
      thirdPartyKey = SPConfig.customThirdPartyKey(),
      credentials = CredentialSync.localCredentials(),
    ).also { validate(it) }
  }

  fun validate(payload: BackupPayload) {
    require(
      payload.schema in CLOUD_SCHEMA..LOCAL_SCHEMA &&
        payload.scripts.size <= 50 &&
        payload.thirdPartyKey.length <= 8192 &&
        (payload.schema != CLOUD_SCHEMA || payload.credentials.isEmpty()) &&
        payload.credentials.size <= 3
    ) { "备份格式无效" }
    val names = hashSetOf<String>()
    var bytes = 0
    payload.scripts.forEach {
      require(it.name.matches(Regex("[^\\\\/:*?\"<>|\\p{Cntrl}]{1,120}\\.js")) && !it.name.startsWith(".") && names.add(it.name.lowercase())) { "脚本名称无效或重复" }
      val size = it.content.toByteArray().size
      bytes += size
      require(size in 1..1024 * 1024 && bytes <= 4 * 1024 * 1024) { "脚本超出备份大小限制" }
    }
    val platforms = hashSetOf<String>()
    payload.credentials.forEach {
      require(
        it.platform in CREDENTIAL_PLATFORMS &&
          platforms.add(it.platform) &&
          it.cookie.isNotBlank() &&
          it.cookie.length <= 256 * 1024 &&
          it.uid.length <= 256 &&
          it.nickname.length <= 512 &&
          it.avatar.length <= 8192 &&
          it.updatedAt.orZero() >= 0
      ) { "平台登录数据无效" }
    }
  }

  /** 校验全部数据、写入暂存目录，再替换；失败时还原原目录。脚本不会在恢复时执行。 */
  suspend fun restore(context: Context, payload: BackupPayload) = withContext(Dispatchers.IO) {
    validate(payload)
    val parent = context.applicationContext.filesDir
    val live = LxLocalScriptStore.dir(context)
    val stage = File(parent, "lx_restore_${java.util.UUID.randomUUID()}").apply { mkdirs() }
    val old = File(parent, "lx_previous_${java.util.UUID.randomUUID()}")
    try {
      payload.scripts.forEach { File(stage, it.name).writeText(it.content) }
      check(live.renameTo(old)) { "暂时无法替换脚本，请重试" }
      if (!stage.renameTo(live)) { old.renameTo(live); error("脚本恢复失败") }
      SPConfig.setThirdPartyKey(payload.thirdPartyKey)
      if (payload.schema >= LOCAL_SCHEMA) CredentialSync.restoreLocal(payload.credentials)
      old.deleteRecursively()
    } finally { stage.deleteRecursively() }
  }

  suspend fun info(): BackupSnapshot = get("/account/backup/info")
  suspend fun download(): BackupSnapshot = get("/account/backup")
  suspend fun upload(payload: BackupPayload, version: Long): BackupSnapshot {
    validate(payload)
    return post("/account/backup", org.json.JSONObject().put("expectedVersion", version)
      .put("payload", org.json.JSONObject(json.encodeToString(payload))).toString())
  }
  suspend fun delete() { post<String>("/account/backup/delete", "{}") }
  suspend fun devices(): List<LoginDevice> = get("/account/devices")
  suspend fun revoke(id: String) { require(id.matches(Regex("[a-f0-9]{64}"))); post<String>("/account/devices/$id/revoke", "{}") }
  private suspend inline fun <reified T> get(path: String): T = withContext(Dispatchers.IO) {
    Get<T>(Api.BASE_API + path) { addHeader("Authorization", "Bearer " + SPConfig.accountToken()); addHeader("Cache-Control", "no-store") }.await()
  }
  private suspend inline fun <reified T> post(path: String, body: String): T = withContext(Dispatchers.IO) {
    Post<T>(Api.BASE_API + path) { addHeader("Authorization", "Bearer " + SPConfig.accountToken()); json(body) }.await()
  }

  /** 本地导出包含用户自己的脚本、第三方密钥与平台登录 Cookie，不包含内置密钥或 QY 密码。 */
  fun encrypt(payload: BackupPayload, password: CharArray): ByteArray {
    require(password.size in 8..128) { "备份密码需为 8–128 位" }
    validate(payload)
    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key(password,salt), GCMParameterSpec(128,iv))
    cipher.updateAAD("QYBK1".toByteArray())
    return "QYBK1".toByteArray() + salt + iv + cipher.doFinal(json.encodeToString(payload).toByteArray())
  }
  fun decrypt(bytes: ByteArray, password: CharArray): BackupPayload {
    require(bytes.size in 50..MAX_BYTES && String(bytes.copyOfRange(0,5)) == "QYBK1") { "不是有效的 QY 备份文件" }
    require(password.size in 8..128) { "请输入正确的备份密码" }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key(password,bytes.copyOfRange(5,21)), GCMParameterSpec(128,bytes.copyOfRange(21,33)))
    cipher.updateAAD("QYBK1".toByteArray())
    val plain = try { cipher.doFinal(bytes.copyOfRange(33,bytes.size)) } catch (e: Exception) { error("密码错误或备份文件已损坏") }
    return json.decodeFromString<BackupPayload>(String(plain, Charsets.UTF_8)).also { validate(it) }
  }
  private fun key(password: CharArray, salt: ByteArray): SecretKeySpec {
    val spec = PBEKeySpec(password,salt,210000,256)
    return try { SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded,"AES") } finally { spec.clearPassword() }
  }

  private fun Long?.orZero(): Long = this ?: 0L
}

package com.qymusic.app.account

import com.drake.net.Get
import com.drake.net.Post
import com.qymusic.app.config.Api
import com.qymusic.app.config.SPConfig
import com.qymusic.app.sync.SyncRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * QY 账号（邮箱 + 密码）与平台登录态云同步的 HTTP 层。
 *
 * 账号接口不做客户端 Sign 校验，改用 Authorization: Bearer <token>。
 */
object AccountRepository {

  private const val PATH = "/account"

  val isLoggedIn: Boolean get() = SPConfig.isAccountLoggedIn()

  val email: String get() = SPConfig.accountEmail()

  /** 发送邮箱验证码：purpose = register（注册）/ reset（找回密码） */
  suspend fun sendCode(email: String, purpose: String) {
    post<String>("$PATH/send-code", listOf("email" to email, "purpose" to purpose))
  }

  suspend fun register(email: String, password: String, code: String): AccountAuth =
    post<AccountAuth>(
      "$PATH/register",
      listOf("email" to email, "password" to password, "code" to code),
    ).also { save(it) }

  suspend fun login(email: String, password: String): AccountAuth =
    post<AccountAuth>("$PATH/login", listOf("email" to email, "password" to password))
      .also { save(it) }

  /** 找回密码：邮箱 + 验证码 + 新密码，成功后不会自动登录 */
  suspend fun resetPassword(email: String, code: String, newPassword: String) {
    post<String>(
      "$PATH/reset-password",
      listOf("email" to email, "code" to code, "newPassword" to newPassword),
    )
  }

  suspend fun info(): AccountInfo = get("$PATH/info")

  suspend fun changePassword(oldPassword: String, newPassword: String) {
    post<String>(
      "$PATH/password",
      listOf("oldPassword" to oldPassword, "newPassword" to newPassword),
    )
    logoutLocal()
  }

  suspend fun logout() {
    post<String>("$PATH/logout", emptyList())
    logoutLocal()
  }

  suspend fun deleteAccount(password: String, code: String) {
    post<String>(
      "$PATH/delete",
      listOf(
        "password" to password,
        "code" to code,
        "acceptedTerms" to true,
        "acceptedDisclaimer" to true,
      ),
    )
    logoutLocal()
  }

  suspend fun credentials(): List<CredentialDto> = get("$PATH/credentials")

  suspend fun putCredential(
    platform: String,
    cookie: String,
    uid: String,
    nickname: String,
    avatar: String,
    accountToken: String = SPConfig.accountToken(),
  ): CredentialDto = post(
    "$PATH/credentials/$platform",
    listOf(
      "cookie" to cookie,
      "uid" to uid,
      "nickname" to nickname,
      "avatar" to avatar,
    ),
    accountToken,
  )

  suspend fun deleteCredential(platform: String, accountToken: String = SPConfig.accountToken()) {
    post<String>("$PATH/credentials/$platform/delete", listOf("platform" to platform), accountToken)
  }

  /** 只清本地登录态和同步会话，不发请求 */
  fun logoutLocal() {
    SPConfig.clearAccount()
    CredentialSync.clearLocal()
    SyncRepository.clear()
  }

  private fun save(auth: AccountAuth) {
    // 换账号时必须丢掉上一个账号的同步会话，否则还能控制上一个账号的设备
    if (SPConfig.accountToken() != auth.token) {
      if (SPConfig.accountToken().isNotBlank()) CredentialSync.clearLocal()
      SyncRepository.clear()
    }
    SPConfig.saveAccount(auth.token, auth.email, auth.expiresAt)
  }

  private suspend inline fun <reified T> get(path: String): T = withContext(Dispatchers.IO) {
    Get<T>(Api.BASE_API + path) {
      addHeader("Authorization", "Bearer " + SPConfig.accountToken())
    }.await()
  }

  private suspend inline fun <reified T> post(
    path: String,
    body: List<Pair<String, Any?>>,
    accountToken: String = SPConfig.accountToken(),
  ): T = withContext(Dispatchers.IO) {
    Post<T>(Api.BASE_API + path) {
      addHeader("Authorization", "Bearer " + accountToken)
      json(*body.toTypedArray())
    }.await()
  }
}

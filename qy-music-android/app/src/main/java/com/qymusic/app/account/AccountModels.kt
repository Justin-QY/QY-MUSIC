package com.qymusic.app.account

import kotlinx.serialization.Serializable

/** 登录 / 注册成功后返回的凭证 */
@Serializable
data class AccountAuth(
  val token: String = "",
  val expiresAt: Long = 0,
  val email: String = "",
)

@Serializable
data class AccountInfo(
  val id: Long = 0,
  val email: String = "",
  val createdAt: Long? = null,
)

/** 云端保存的平台登录态 */
@Serializable
data class CredentialDto(
  val platform: String = "",
  val cookie: String = "",
  val uid: String = "",
  val nickname: String = "",
  val avatar: String = "",
  val version: Long = 0,
  val updatedAt: Long? = null,
)

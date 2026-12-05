package com.qymusic.app.account

import com.qymusic.app.QYMusicApplication
import com.qymusic.app.config.SPConfig

/**
 * 平台登录态（网易云 / QQ / 酷狗）云同步。
 *
 * - 平台登录或退出时自动上传 / 删除云端记录；
 * - 登录 QY 账号后拉一次云端记录并落地到本地；
 * - 用 updatedAt 判断云端和本地谁更新，避免旧数据覆盖新登录。
 */
object CredentialSync {

  /** 正在把云端数据写回本地，期间不再触发上传，避免死循环 */
  @Volatile
  private var applying = false

  fun upload(platform: String) {
    if (applying || !AccountRepository.isLoggedIn) {
      return
    }
    val cookie: String
    val uid: String
    val nickname: String
    val avatar: String
    when (platform) {
      "qq" -> {
        cookie = SPConfig.qqCookie(); uid = SPConfig.qqUin()
        nickname = SPConfig.qqNickname(); avatar = SPConfig.qqAvatar()
      }
      "kg" -> {
        cookie = SPConfig.kugouCookie(); uid = SPConfig.kugouUid().toString()
        nickname = SPConfig.kugouNickname(); avatar = SPConfig.kugouAvatar()
      }
      else -> {
        cookie = SPConfig.neteaseCookie(); uid = SPConfig.neteaseUid().toString()
        nickname = SPConfig.neteaseNickname(); avatar = SPConfig.neteaseAvatar()
      }
    }
    if (cookie.isBlank()) {
      return
    }
    QYMusicApplication.launchInApp {
      runCatching { AccountRepository.putCredential(platform, cookie, uid, nickname, avatar) }
        .onSuccess { SPConfig.setCredentialUpdatedAt(platform, it.updatedAt ?: System.currentTimeMillis()) }
    }
  }

  fun remove(platform: String) {
    if (applying || !AccountRepository.isLoggedIn) {
      return
    }
    SPConfig.setCredentialUpdatedAt(platform, 0L)
    QYMusicApplication.launchInApp {
      runCatching { AccountRepository.deleteCredential(platform) }
    }
  }

  suspend fun downloadAll() {
    if (!AccountRepository.isLoggedIn) {
      return
    }
    val list = runCatching { AccountRepository.credentials() }.getOrNull() ?: return
    applying = true
    try {
      list.forEach { dto ->
        if (dto.cookie.isBlank()) {
          return@forEach
        }
        val local = SPConfig.credentialUpdatedAt(dto.platform)
        val remote = dto.updatedAt ?: 0L
        if (remote < local) {
          return@forEach
        }
        when (dto.platform) {
          "qq" -> SPConfig.saveQqLogin(dto.cookie, dto.uid, dto.nickname, dto.avatar)
          "kg" -> SPConfig.saveKugouLogin(
            dto.cookie, dto.uid.toLongOrNull() ?: 0L, dto.nickname, dto.avatar
          )
          "wy" -> SPConfig.saveNeteaseLogin(
            dto.cookie, dto.uid.toLongOrNull() ?: 0L, dto.nickname, dto.avatar
          )
        }
        SPConfig.setCredentialUpdatedAt(dto.platform, remote)
      }
    } finally {
      applying = false
    }
  }
}

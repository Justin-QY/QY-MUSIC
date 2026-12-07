package com.qymusic.app.model

import kotlinx.serialization.Serializable

@Serializable
data class UserAlbumShelf(
  val status: String = "unavailable",
  val message: String = "",
  val favorites: List<UserAlbum> = emptyList(),
  val purchased: List<UserAlbum> = emptyList(),
  val favoritesSupported: Boolean = false,
  val purchasedSupported: Boolean = false,
)

@Serializable
data class UserAlbum(
  val platform: String = "",
  val id: String = "",
  val name: String = "",
  val artist: String = "",
  val pic: String = "",
  val releaseDate: String = "",
  val songCount: Int = 0,
) : java.io.Serializable {
  val subtitle: String get() = listOf(artist, releaseDate.take(10)).filter { it.isNotBlank() }.joinToString(" · ")
}

@Serializable
data class UserAlbumDetail(
  val album: UserAlbum = UserAlbum(),
  val desc: String = "",
  val songs: List<MusicModel> = emptyList(),
)

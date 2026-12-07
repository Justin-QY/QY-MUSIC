package com.qymusic.app.model

import kotlinx.serialization.Serializable

@Serializable
data class PersonalHomeFeed(
  val userId: Long = 0,
  val status: String = "unavailable",
  val message: String = "",
  val sections: List<PersonalHomeSection> = emptyList(),
)

@Serializable
data class PersonalHomeSection(
  val id: String = "",
  val title: String = "",
  val kind: String = "",
  val songs: List<MusicModel> = emptyList(),
  val playlists: List<PlayListModel> = emptyList(),
)

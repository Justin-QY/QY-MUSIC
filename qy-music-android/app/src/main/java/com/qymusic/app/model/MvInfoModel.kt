package com.qymusic.app.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class MvInfoModel(
  val source: String = "",
  val title: String = "",
  val artist: String = "",
  val cover: String = "",
  val duration: Long = 0L,
  @SerialName("mvId")
  val mvId: String = "",
  val variants: List<MvVariantModel> = emptyList(),
)

@Serializable
data class MvVariantModel(
  val label: String = "",
  val url: String = "",
  val format: String = "",
  val size: Long? = null,
)

package com.qymusic.app.model

import kotlinx.serialization.Serializable
import com.qymusic.app.utils.formatCN

@Serializable
data class PlayListModel (
  val desc: String = "",
  val id: Long = 0,
  val img: String = "",
  val img700: String = "",
  val info: String = "",
  val listencnt: Long = 0,
  val name: String = "",
  val total: Long = 0,
  val uname: String = "",
  val userName: String = "",
  val tag: String = "",
  /** 歌单所属平台；为空时沿用当前曲库，兼容旧缓存和服务端数据。 */
  val source: String = "",
  val musicList: List<MusicModel> = emptyList()
): java.io.Serializable {

  /** 播放量文案；没有播放量数据时返回空串，避免卡片上出现「0」 */
  val listenCountStr: String get() = if (listencnt <= 0) "" else listencnt.formatCN()

}

package com.qymusic.app.ui.fragment.recommend

import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.setPadding
import com.drake.engine.utils.dp
import com.google.android.material.color.MaterialColors
import com.qymusic.app.R
import com.qymusic.app.databinding.ItemHomeSongBinding
import com.qymusic.app.databinding.ItemPlaylistBinding
import com.qymusic.app.model.MusicModel
import com.qymusic.app.model.PersonalHomeFeed
import com.qymusic.app.model.PlayListModel

/** 同一套首页布局服务三个平台；栏目标题和内容来自各自账号接口。 */
class PersonalHomeRenderer(
  private val container: LinearLayout,
  private val play: (List<MusicModel>) -> Unit,
  private val openPlaylist: (PlayListModel) -> Unit,
  private val enqueue: (MusicModel) -> Unit,
) {
  fun render(feed: PersonalHomeFeed?) {
    container.removeAllViews()
    val context = container.context
    val inflater = LayoutInflater.from(context)
    feed?.sections?.take(18)?.forEach { section ->
      val songs = section.songs.filter { it.id != 0L && it.name.isNotBlank() }
      val playlists = section.playlists.filter { it.id > 0 && it.name.isNotBlank() }
      if (songs.isEmpty() && playlists.isEmpty()) return@forEach
      val header = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(20.dp, 22.dp, 20.dp, 8.dp)
      }
      header.addView(TextView(context).apply {
        text = section.title
        textSize = 18f
        setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
      }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
      if (songs.isNotEmpty()) header.addView(TextView(context).apply {
        text = "播放全部"
        textSize = 12f
        gravity = Gravity.CENTER
        minHeight = 48.dp
        setPadding(12.dp)
        setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
        setOnClickListener { play(songs) }
        contentDescription = "播放${section.title}全部歌曲"
      })
      container.addView(header)
      val scroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        setPadding(20.dp, 0, 20.dp, 0)
        // 首页内嵌 ViewPager2：横向手势由内容行处理，竖向仍交给首页。
        setOnTouchListener { _, event ->
          if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) parent.requestDisallowInterceptTouchEvent(true)
          false
        }
      }
      val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
      scroll.addView(row)
      if (songs.isNotEmpty()) {
        val width = ((context.resources.displayMetrics.widthPixels - 64.dp).coerceAtLeast(240.dp)).coerceAtMost(420.dp)
        songs.take(30).chunked(3).forEachIndexed { groupIndex, group ->
          val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
          group.forEachIndexed { index, song ->
            val item = ItemHomeSongBinding.inflate(inflater, column, false)
            item.m = song
            item.executePendingBindings()
            item.root.contentDescription = "播放 ${song.name}，${song.artist}"
            item.root.setOnClickListener { play(songs.drop(groupIndex * 3 + index) + songs.take(groupIndex * 3 + index)) }
            item.root.setOnLongClickListener { enqueue(song); true }
            column.addView(item.root)
          }
          row.addView(column, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = 16.dp })
        }
      } else {
        playlists.take(18).forEach { playlist ->
          val item = ItemPlaylistBinding.inflate(inflater, row, false)
          item.m = playlist
          item.executePendingBindings()
          item.root.contentDescription = "打开歌单 ${playlist.name}"
          item.root.setOnClickListener { openPlaylist(playlist) }
          val width = ((context.resources.displayMetrics.widthPixels - 64.dp) / 2.6f).toInt().coerceIn(112.dp, 168.dp)
          row.addView(item.root, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = 12.dp })
        }
      }
      container.addView(scroll)
    }
    container.setPadding(0, 0, 0, 24.dp)
  }
}

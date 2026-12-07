package com.qymusic.app.ui.fragment.album

import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import com.drake.brv.utils.models
import com.drake.net.utils.scope
import com.drake.tooltip.toast
import com.qymusic.app.R
import com.qymusic.app.base.BaseMusicNavFragment
import com.qymusic.app.databinding.FragmentAlbumInfoBinding
import com.qymusic.app.model.UserAlbum
import com.qymusic.app.model.setupMusicRv
import com.qymusic.app.utils.CloudRepository

/** 云端收藏 / 已购专辑详情：曲目来自对应平台的公开专辑接口。 */
class AlbumInfoFragment :
  BaseMusicNavFragment<FragmentAlbumInfoBinding>(R.layout.fragment_album_info) {

  override fun openMediaController() = true

  override fun getMusicModels() = binding.albumRv.models

  private val album: UserAlbum get() = AlbumInfoFragmentArgs.fromBundle(requireArguments()).album

  override fun initView() {
    setAppbar(binding.toolbar, binding.collapsingToolbarLayout)
    binding.m = album
    binding.tvCount.text = if (album.songCount > 0) "共${album.songCount}首" else album.subtitle
    binding.tvDesc.text = album.subtitle
    binding.albumRv.setupMusicRv(this)
    binding.btnPlay.setOnClickListener {
      val songs = binding.albumRv.models.orEmpty()
      if (songs.isEmpty()) toast("专辑曲目还没有加载") else addPlaylist(songs)
    }
  }

  override fun initData() {
    binding.page.onRefresh {
      scope {
        val detail = CloudRepository.albumDetail(album)
        val merged = detail.album.copy(
          name = detail.album.name.ifBlank { album.name },
          artist = detail.album.artist.ifBlank { album.artist },
          pic = detail.album.pic.ifBlank { album.pic },
        )
        binding.m = merged
        binding.tvCount.text = "共${detail.songs.size}首"
        val desc = detail.desc.replace(Regex("\\s+"), " ").trim()
        binding.tvDesc.text = listOf(merged.subtitle, desc).filter { it.isNotBlank() }.joinToString("\n")
        binding.tvDesc.isVisible = binding.tvDesc.text.isNotBlank()
        mainViewModel.markMusicStates(detail.songs)
        addData(detail.songs) { false }
        if (detail.songs.isEmpty()) showEmpty()
      }
    }.showLoading()
  }

  override fun onStart() {
    super.onStart()
    lightStatusBar(false)
  }

  override fun onStop() {
    super.onStop()
    lightStatusBar(true)
  }

  private fun lightStatusBar(isLight: Boolean) {
    WindowCompat.getInsetsController(requireActivity().window, binding.root).isAppearanceLightStatusBars = isLight
  }
}

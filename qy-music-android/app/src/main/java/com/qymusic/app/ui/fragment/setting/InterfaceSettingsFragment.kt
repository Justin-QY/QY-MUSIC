package com.qymusic.app.ui.fragment.setting

import android.graphics.Color
import androidx.appcompat.app.AppCompatDelegate
import androidx.navigation.fragment.findNavController
import com.drake.tooltip.toast
import com.qymusic.app.R
import com.qymusic.app.base.BaseMusicAppbarFragment
import com.qymusic.app.config.NavModules
import com.qymusic.app.config.SPConfig
import com.qymusic.app.databinding.FragmentInterfaceSettingsBinding

/**
 * 界面设置（设置 → 界面设置）。
 *
 * - 首页曲库：写入 [SPConfig.CATALOG_SOURCE] 后回到首页并强制重建，
 *   首页、排行榜、歌手、歌单、搜索与歌词统一按新曲库取数，播放不受影响；
 * - 曲库搜索：进入 [SearchSourceFragment] 配置聚合搜索与启用平台。
 *
 * 页面不持有状态，onResume 重新同步一次。
 */
class InterfaceSettingsFragment :
  BaseMusicAppbarFragment<FragmentInterfaceSettingsBinding>(R.layout.fragment_interface_settings) {

  companion object {

    /** 主题标签：跟随系统 / 浅色 / 深色 */
    fun themeLabel(mode: Int): String = when (mode) {
      AppCompatDelegate.MODE_NIGHT_NO -> "浅色"
      AppCompatDelegate.MODE_NIGHT_YES -> "深色"
      else -> "跟随系统"
    }

    /** 首页曲库名称：网易云 / QQ音乐 / 酷狗 */
    fun catalogLabel(): String = SPConfig.platformLabel(SPConfig.catalogSource())

    /** 聚合搜索开关标签 */
    fun aggregateSearchLabel(): String =
      if (SPConfig.isAggregateSearch()) "聚合搜索开" else "聚合搜索关"

    /** 歌词字号标签：小 / 标准 / 大 / 特大 */
    private fun lyricSizeLabel(): String = when (SPConfig.lyricFontSize()) {
      SPConfig.LYRIC_FONT_SIZE_SMALL -> "小"
      SPConfig.LYRIC_FONT_SIZE_NORMAL -> "标准"
      SPConfig.LYRIC_FONT_SIZE_LARGE -> "大"
      SPConfig.LYRIC_FONT_SIZE_XLARGE -> "特大"
      else -> "自定义"
    }

    /** 歌词设置入口摘要：字号 + 翻译 + 超级岛 */
    private fun lyricSummary(): String {
      val translation = if (SPConfig.isLyricTranslationEnabled()) "翻译开" else "翻译关"
      val island = if (SPConfig.isLyricSuperIslandEnabled()) "超级岛开" else "超级岛关"
      return "字号${lyricSizeLabel()} · $translation · $island"
    }
  }

  override fun initView() {
    // 与设置页、通用设置一致的磨砂玻璃背景 + 透明 AppBar
    baseContentBinding.root.setBackgroundResource(R.drawable.bg_settings_glass)
    baseContentBinding.appbar.setBackgroundColor(Color.TRANSPARENT)
    baseContentBinding.toolbar.setBackgroundColor(Color.TRANSPARENT)

    initThemeToggle()
    initCatalogToggle()
    initAskSwitchToggle()
    binding.switchPersonalHome.isChecked = SPConfig.personalHomeEnabled()
    binding.switchPersonalHome.setOnCheckedChangeListener { _, checked -> SPConfig.setPersonalHomeEnabled(checked) }

    binding.itemNavManager.setOnClickListener {
      navigateToDestination(R.id.navManagerFragment)
    }

    binding.itemLyricSettings.setOnClickListener {
      navigateToDestination(R.id.lyricsSettingsFragment)
    }

    binding.itemCloudManager.setOnClickListener {
      navigateToDestination(R.id.moduleManagerFragment)
    }

    binding.itemSearchSource.setOnClickListener {
      navigateToDestination(R.id.searchSourceFragment)
    }
  }

  override fun initData() {
  }

  override fun onResume() {
    super.onResume()
    syncTheme()
    updateCatalogButtons()
    syncAskSwitchToggle()
    binding.tvLyricSettingsState.text = lyricSummary()
    binding.tvNavManagerState.text =
      "${NavModules.visible().size} 个模块显示在底栏，点击管理"
    binding.tvCloudManagerState.text =
      "${SPConfig.enabledCloudPlatforms().size} 个平台已启用，点击管理"
    binding.tvSearchSourceState.text =
      "${aggregateSearchLabel()} · ${SPConfig.enabledSearchPlatforms().size} 个平台"
  }

  // ------------------------------------------------------------------ 主题

  private fun initThemeToggle() {
    binding.toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
      if (!isChecked) {
        return@addOnButtonCheckedListener
      }
      val mode = when (checkedId) {
        R.id.btn_theme_light -> AppCompatDelegate.MODE_NIGHT_NO
        R.id.btn_theme_dark -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
      }
      if (mode == SPConfig.themeMode()) {
        return@addOnButtonCheckedListener
      }
      SPConfig.setThemeMode(mode)
      AppCompatDelegate.setDefaultNightMode(mode)
    }
  }

  private fun syncTheme() {
    val checkedId = when (SPConfig.themeMode()) {
      AppCompatDelegate.MODE_NIGHT_NO -> R.id.btn_theme_light
      AppCompatDelegate.MODE_NIGHT_YES -> R.id.btn_theme_dark
      else -> R.id.btn_theme_system
    }
    if (binding.toggleTheme.checkedButtonId != checkedId) {
      binding.toggleTheme.check(checkedId)
    }
    binding.tvThemeHint.text = "当前：${themeLabel(SPConfig.themeMode())}"
  }

  // ------------------------------------------------------------------ 曲库

  private fun initCatalogToggle() {
    updateCatalogButtons()
    binding.btnCatalogWy.setOnClickListener { selectCatalog(SPConfig.SOURCE_NETEASE) }
    binding.btnCatalogQq.setOnClickListener { selectCatalog(SPConfig.SOURCE_QQ) }
    binding.btnCatalogKw.setOnClickListener { selectCatalog(SPConfig.SOURCE_KUGOU) }
  }

  private fun selectCatalog(source: String) {
    if (source == SPConfig.catalogSource()) {
      return
    }
    SPConfig.setCatalogSource(source)
    updateCatalogButtons()
    toast(
      when (source) {
        SPConfig.SOURCE_KUGOU -> "已切换到酷狗曲库，正在刷新首页"
        SPConfig.SOURCE_QQ -> "已切换到 QQ 音乐曲库，正在刷新首页"
        else -> "已切换到网易云曲库，正在刷新首页"
      }
    )
    reloadHomeWithNewCatalog()
  }

  private fun updateCatalogButtons() {
    val source = SPConfig.catalogSource()
    styleCatalogButton(binding.btnCatalogWy, source == SPConfig.SOURCE_NETEASE)
    styleCatalogButton(binding.btnCatalogQq, source == SPConfig.SOURCE_QQ)
    styleCatalogButton(binding.btnCatalogKw, source == SPConfig.SOURCE_KUGOU)
  }

  /**
   * 登录云端平台后询问是否把首页曲库切到该平台（默认开启）。
   * 开启后只在登录成功且曲库不一致时提示，用户确认后才切换，不会自动改。
   */
  private fun initAskSwitchToggle() {
    syncAskSwitchToggle()
    binding.switchAskSwitchCatalog.setOnCheckedChangeListener { _, checked ->
      if (checked == SPConfig.switchCatalogOnLogin()) {
        return@setOnCheckedChangeListener
      }
      SPConfig.setSwitchCatalogOnLogin(checked)
      updateAskSwitchHint(checked)
    }
  }

  private fun syncAskSwitchToggle() {
    val enabled = SPConfig.switchCatalogOnLogin()
    if (binding.switchAskSwitchCatalog.isChecked != enabled) {
      binding.switchAskSwitchCatalog.isChecked = enabled
    }
    updateAskSwitchHint(enabled)
  }

  private fun updateAskSwitchHint(enabled: Boolean) {
    binding.tvAskSwitchCatalogHint.text = if (enabled) {
      "已开启：登录成功后，首页曲库自动切到该平台"
    } else {
      "已关闭：登录后保留当前首页曲库"
    }
  }

  private fun styleCatalogButton(view: android.widget.TextView, selected: Boolean) {
    view.setBackgroundResource(
      if (selected) R.drawable.bg_segment_selected else android.R.color.transparent
    )
    val attr = if (selected) {
      com.google.android.material.R.attr.colorOnSurface
    } else {
      com.google.android.material.R.attr.colorOnSurfaceVariant
    }
    view.setTextColor(com.google.android.material.color.MaterialColors.getColor(view, attr))
  }

  /**
   * 切换曲库后回到首页并强制重建，保证首页、榜单等页面按新音源重新拉取数据。
   */
  private fun reloadHomeWithNewCatalog() {
    try {
      val navOptions = androidx.navigation.NavOptions.Builder()
        .setPopUpTo(R.id.homeFragment, true)
        .setLaunchSingleTop(true)
        .build()
      findNavController().navigate(R.id.homeFragment, null, navOptions)
    } catch (e: Exception) {
      // 兜底：导航失败时至少重建 Activity
      try {
        requireActivity().recreate()
      } catch (ignored: Exception) {
      }
    }
  }
}

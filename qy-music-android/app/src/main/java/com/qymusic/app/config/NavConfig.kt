package com.qymusic.app.config

import androidx.navigation.NavDestination
import androidx.navigation.fragment.FragmentNavigator

private const val SETTINGS_FRAGMENT_PREFIX = "com.qymusic.app.ui.fragment.setting."

/**
 * 设置模块只承载配置项，不显示全局迷你播放栏。
 * 设置主页和所有二级页面都在同一包内，进入这些页面时统一隐藏。
 */
fun NavDestination.shouldShowPlayerBar(): Boolean {
  if (this !is FragmentNavigator.Destination) {
    return true
  }
  return className?.startsWith(SETTINGS_FRAGMENT_PREFIX) != true
}

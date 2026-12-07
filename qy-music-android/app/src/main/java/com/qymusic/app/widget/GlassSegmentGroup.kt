package com.qymusic.app.widget

import android.content.Context
import android.content.res.ColorStateList
import android.util.AttributeSet
import android.view.View
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.MaterialColors
import com.qymusic.app.R

/** 设置、首页、搜索和登录共用的磨砂分段选择，保留原单选/无障碍语义。 */
class GlassSegmentGroup @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
  MaterialButtonToggleGroup(context, attrs) {
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
  init {
    setBackgroundResource(R.drawable.bg_segment_container)
    setPadding(dp(4), dp(4), dp(4), dp(4))
    clipToPadding = false
  }
  override fun onViewAdded(child: View) {
    super.onViewAdded(child)
    if (child !is MaterialButton) return
    child.minWidth = 0
    child.minimumWidth = 0
    child.minHeight = dp(48)
    child.minimumHeight = dp(48)
    child.layoutParams.height = dp(48)
    child.insetTop = 0
    child.insetBottom = 0
    child.setPadding(dp(8), 0, dp(8), 0)
    child.textSize = 13f
    child.maxLines = 1
    child.isAllCaps = false
    child.strokeWidth = 0
    child.backgroundTintList = ColorStateList(
      arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
      intArrayOf(context.getColor(R.color.glass_selected), android.graphics.Color.TRANSPARENT),
    )
    child.setTextColor(MaterialColors.getColor(child, com.google.android.material.R.attr.colorOnSurface))
  }
  override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
    super.onLayout(changed, l, t, r, b)
    // MaterialButtonToggleGroup 默认抹平内部圆角，布局后恢复各滑块的完整圆角。
    for (index in 0 until childCount) (getChildAt(index) as? MaterialButton)?.let {
      it.shapeAppearanceModel = it.shapeAppearanceModel.toBuilder().setAllCornerSizes(dp(24).toFloat()).build()
    }
  }
}

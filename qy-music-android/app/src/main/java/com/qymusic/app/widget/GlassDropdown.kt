package com.qymusic.app.widget

import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import com.qymusic.app.R

/** 贴近触发位置的紧凑磨砂下拉菜单；selected 为 -1 时作为操作菜单使用。 */
object GlassDropdown {
  fun show(anchor: View, items: List<String>, selected: Int = -1, onPick: (Int) -> Unit): PopupWindow {
    val context = anchor.context
    val density = context.resources.displayMetrics.density
    fun dp(value: Int) = (value * density).toInt()
    val onSurface = MaterialColors.getColor(anchor, com.google.android.material.R.attr.colorOnSurface)
    val primary = MaterialColors.getColor(anchor, androidx.appcompat.R.attr.colorPrimary)
    val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6), dp(6), dp(6), dp(6)) }
    val scroll = ScrollView(context).apply {
      background = ContextCompat.getDrawable(context, R.drawable.bg_glass_menu)
      elevation = dp(12).toFloat(); clipToOutline = true; isVerticalScrollBarEnabled = false
      addView(list)
    }
    val popup = PopupWindow(scroll, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
      setBackgroundDrawable(ColorDrawable(0)); isOutsideTouchable = true; elevation = dp(12).toFloat()
      animationStyle = android.R.style.Animation_Dialog
    }
    items.forEachIndexed { index, label ->
      val active = index == selected
      list.addView(TextView(context).apply {
        text = label; maxLines = 2; gravity = Gravity.CENTER_VERTICAL
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(if (active) primary else onSurface)
        if (active) { setTypeface(typeface, android.graphics.Typeface.BOLD); setBackgroundResource(R.drawable.bg_glass_menu_selected) }
        else { val tv = TypedValue(); context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true); setBackgroundResource(tv.resourceId) }
        minHeight = dp(44); minWidth = dp(148); setPadding(dp(16), dp(10), dp(24), dp(10))
        isSelected = active
        setOnClickListener { popup.dismiss(); onPick(index) }
      }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    val screen = context.resources.displayMetrics
    val maxWidth = (screen.widthPixels * 0.72f).toInt()
    scroll.measure(View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
    val width = scroll.measuredWidth.coerceIn(dp(160), maxWidth)
    val height = scroll.measuredHeight.coerceAtMost(dp(320))
    popup.width = width; popup.height = height
    val location = IntArray(2).also { anchor.getLocationOnScreen(it) }
    val margin = dp(12)
    // 靠右的触发控件（如音质按钮）右对齐，其余左对齐；放不下时在上方展开。
    val alignRight = location[0] + anchor.width / 2 > screen.widthPixels / 2
    var x = if (alignRight) location[0] + anchor.width - width else location[0]
    x = x.coerceIn(margin, screen.widthPixels - width - margin)
    val below = location[1] + anchor.height + dp(4)
    val y = if (below + height < screen.heightPixels - margin) below
      else (location[1] - height - dp(4)).coerceAtLeast(margin)
    popup.showAtLocation(anchor.rootView, Gravity.NO_GRAVITY, x, y)
    if (selected >= 0) list.getChildAt(selected)?.let { child -> scroll.post { scroll.scrollTo(0, (child.top - height / 3).coerceAtLeast(0)) } }
    return popup
  }
}

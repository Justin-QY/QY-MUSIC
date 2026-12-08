package com.qymusic.app.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.widget.AppCompatImageView
import com.google.android.material.color.MaterialColors

/**
 * 固定 56dp 的紧凑底部导航。
 *
 * Material 的 BottomNavigationView 内部按 80dp 排版，强行压到 56dp 会裁掉图标。
 * 这里直接使用 24dp 图标 + 12sp 文案，选中状态放在轻量胶囊指示层中。
 */
class CompactBottomNav @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

  data class Item(
    val id: Int,
    val title: String,
    @DrawableRes val icon: Int,
  )

  private data class BoundItem(
    val item: Item,
    val root: View,
    val indicator: View,
    val iconView: AppCompatImageView,
    val label: TextView,
  )

  private val boundItems = mutableListOf<BoundItem>()
  private var itemSelectedListener: ((Int) -> Boolean)? = null

  var selectedItemId: Int = View.NO_ID
    private set

  init {
    orientation = HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    clipToPadding = false
  }

  fun setItems(items: List<Item>) {
    removeAllViews()
    boundItems.clear()
    selectedItemId = View.NO_ID

    items.forEach { item ->
      val root = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        contentDescription = item.title
        layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
        background = rippleBackground()
        setOnClickListener {
          if (itemSelectedListener?.invoke(item.id) != false) {
            setSelectedItem(item.id)
          }
        }
      }

      val indicator = FrameLayout(context).apply {
        layoutParams = LayoutParams(dp(48), dp(28))
        isClickable = false
        background = GradientDrawable().apply {
          shape = GradientDrawable.RECTANGLE
          cornerRadius = dp(14).toFloat()
          setColor(Color.TRANSPARENT)
        }
      }
      val iconView = AppCompatImageView(context).apply {
        setImageResource(item.icon)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
      }
      indicator.addView(iconView)

      val label = TextView(context).apply {
        text = item.title
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, dp(16)).apply {
          topMargin = dp(1)
        }
      }

      root.addView(indicator)
      root.addView(label)
      addView(root)
      boundItems += BoundItem(item, root, indicator, iconView, label)
    }
    renderSelected()
  }

  fun setOnItemSelectedListener(listener: (Int) -> Boolean) {
    itemSelectedListener = listener
  }

  fun setSelectedItem(itemId: Int) {
    if (boundItems.none { it.item.id == itemId }) return
    if (selectedItemId == itemId) return
    selectedItemId = itemId
    renderSelected()
  }

  private fun renderSelected() {
    val activeColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
    val inactiveColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
    boundItems.forEach { bound ->
      val selected = bound.item.id == selectedItemId
      bound.root.isSelected = selected
      bound.iconView.imageTintList = ColorStateList.valueOf(if (selected) activeColor else inactiveColor)
      bound.iconView.alpha = if (selected) 1f else 0.82f
      bound.label.setTextColor(if (selected) activeColor else inactiveColor)
      bound.label.typeface = if (selected) {
        Typeface.create("sans-serif-medium", Typeface.NORMAL)
      } else {
        Typeface.create("sans-serif", Typeface.NORMAL)
      }
      (bound.indicator.background as? GradientDrawable)?.setColor(
        if (selected) SELECTED_INDICATOR else Color.TRANSPARENT
      )
    }
  }

  private fun rippleBackground(): RippleDrawable {
    val mask = GradientDrawable().apply {
      shape = GradientDrawable.RECTANGLE
      cornerRadius = dp(16).toFloat()
      setColor(Color.WHITE)
    }
    return RippleDrawable(ColorStateList.valueOf(RIPPLE_COLOR), null, mask)
  }

  private fun dp(value: Int): Int =
    (value * resources.displayMetrics.density + 0.5f).toInt()

  private companion object {
    const val SELECTED_INDICATOR = 0x66FFFFFF
    const val RIPPLE_COLOR = 0x1A000000
  }
}

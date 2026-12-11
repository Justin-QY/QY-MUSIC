package com.qymusic.app.widget

import android.content.Context
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import java.security.MessageDigest

/** 仅对封面底图做低分辨率模糊，文字与按钮独立绘制；旧 Android 同样可用。 */
class FrostedPlayerSurface @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
  private var artwork: Bitmap? = null
  private var request: CustomTarget<Bitmap>? = null
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  private val rect = RectF()
  private val path = Path()
  private var lastModel: Any? = null
  var rounded = true
  init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; isClickable = false }

  fun setArtwork(model: Any?) {
    if (lastModel == model && request != null) return
    lastModel = model
    request?.let { Glide.with(this).clear(it) }
    artwork = null
    invalidate()
    val target = object : CustomTarget<Bitmap>(64, 64) {
      override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) { artwork = resource; invalidate() }
      override fun onLoadCleared(placeholder: Drawable?) { artwork = null; invalidate() }
    }
    request = target
    Glide.with(this).asBitmap().load(model).override(64, 64).centerCrop().transform(SoftCover()).into(target)
  }
  override fun onDetachedFromWindow() {
    request?.let { Glide.with(context.applicationContext).clear(it) }
    request = null
    artwork = null
    super.onDetachedFromWindow()
  }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); setArtwork(lastModel) }
  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val mini = rounded
    val radius = if (rounded) 20f * resources.displayMetrics.density else 0f
    rect.set(0f, 0f, width.toFloat(), height.toFloat())
    path.reset(); path.addRoundRect(rect, radius, radius, Path.Direction.CW)
    canvas.save(); canvas.clipPath(path)
    canvas.drawColor(
      when {
        dark && mini -> Color.rgb(28, 35, 58)
        dark -> Color.rgb(26, 32, 44)
        mini -> Color.rgb(225, 233, 255)
        else -> Color.rgb(237, 243, 252)
      }
    )
    artwork?.let {
      paint.alpha = when {
        mini -> 34
        else -> 60
      }
      canvas.drawBitmap(it, null, rect, paint)
      paint.alpha = 255
    }
    paint.color = when {
      dark && mini -> 0xC21E2942.toInt()
      dark -> 0xB01A202C.toInt()
      mini -> 0xC8F1F4FF.toInt()
      else -> 0xB8F9FBFF.toInt()
    }
    canvas.drawRect(rect, paint)
    paint.shader = LinearGradient(
      0f,
      0f,
      width.toFloat(),
      height.toFloat(),
      when {
        dark && mini -> 0x34FFFFFF
        dark -> 0x20FFFFFF
        mini -> 0xA8FFFFFF.toInt()
        else -> 0x8CFFFFFF.toInt()
      },
      when {
        dark && mini -> 0x081A2540
        dark -> 0x02000000
        mini -> 0x24B8CCFF
        else -> 0x10D6E4FF
      },
      Shader.TileMode.CLAMP
    )
    canvas.drawRect(rect, paint); paint.shader = null
    if (rounded) {
      paint.style = Paint.Style.STROKE; paint.strokeWidth = resources.displayMetrics.density
      paint.color = if (dark) 0x40FFFFFF else 0xD8FFFFFF.toInt()
      rect.inset(paint.strokeWidth / 2, paint.strokeWidth / 2)
      canvas.drawRoundRect(rect, radius, radius, paint); paint.style = Paint.Style.FILL
    }
    canvas.restore()
  }

  /** 三次盒式模糊在 Glide 工作线程执行，最多 64×64 像素，无逐帧抓屏。 */
  private class SoftCover : BitmapTransformation() {
    override fun transform(pool: BitmapPool, input: Bitmap, outWidth: Int, outHeight: Int): Bitmap {
      val w = input.width; val h = input.height
      var source = IntArray(w * h); var dest = IntArray(source.size)
      input.getPixels(source, 0, w, 0, 0, w, h)
      repeat(3) {
        for (y in 0 until h) for (x in 0 until w) {
          var red = 0; var green = 0; var blue = 0; var count = 0
          for (dy in -5..5) for (dx in -5..5) {
            val pixel = source[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
            red += Color.red(pixel); green += Color.green(pixel); blue += Color.blue(pixel); count++
          }
          dest[y * w + x] = Color.rgb(red / count, green / count, blue / count)
        }
        val old = source; source = dest; dest = old
      }
      return pool.get(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(source, 0, w, 0, 0, w, h) }
    }
    override fun updateDiskCacheKey(digest: MessageDigest) { digest.update("qy.frosted.cover.v1".toByteArray()) }
    override fun equals(other: Any?) = other is SoftCover
    override fun hashCode() = 318771
  }
}

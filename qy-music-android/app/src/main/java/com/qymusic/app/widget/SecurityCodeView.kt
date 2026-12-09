package com.qymusic.app.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors
import kotlin.math.max
import kotlin.random.Random

/**
 * 登录表单的轻量图形验证码。点击整张验证码即可换一张。
 */
class SecurityCodeView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
  defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

  companion object {
    private const val CODE_LENGTH = 4
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
  }

  private val random = Random(System.nanoTime())
  private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textAlign = Paint.Align.CENTER
    typeface = android.graphics.Typeface.create(
      android.graphics.Typeface.MONOSPACE,
      android.graphics.Typeface.BOLD,
    )
  }
  private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = resources.displayMetrics.density
  }
  private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textAlign = Paint.Align.RIGHT
    textSize = 9f * resources.displayMetrics.scaledDensity
  }

  var code: String = ""
    private set

  init {
    isClickable = true
    isFocusable = true
    setOnClickListener { refresh() }
    refresh()
  }

  fun refresh() {
    code = buildString(CODE_LENGTH) {
      repeat(CODE_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
    }
    contentDescription = "图形验证码，点击换一张"
    invalidate()
  }

  fun isValid(input: CharSequence?): Boolean =
    input?.toString()?.trim()?.equals(code, ignoreCase = true) == true

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val width = width.toFloat()
    val height = height.toFloat()
    if (width <= 0f || height <= 0f || code.isBlank()) return

    val primary = MaterialColors.getColor(
      this,
      androidx.appcompat.R.attr.colorPrimary,
      android.graphics.Color.BLACK,
    )
    val onSurface = MaterialColors.getColor(
      this,
      com.google.android.material.R.attr.colorOnSurface,
      android.graphics.Color.BLACK,
    )

    linePaint.color = primary
    linePaint.alpha = 42
    repeat(3) {
      val startY = random.nextFloat() * height
      val endY = random.nextFloat() * height
      canvas.drawLine(width * 0.06f, startY, width * 0.94f, endY, linePaint)
    }

    dotPaint.color = onSurface
    dotPaint.alpha = 28
    repeat(22) {
      canvas.drawCircle(
        width * random.nextFloat(),
        height * random.nextFloat(),
        max(1f, resources.displayMetrics.density * random.nextFloat()),
        dotPaint,
      )
    }

    textPaint.textSize = minOf(height * 0.50f, 23f * resources.displayMetrics.scaledDensity)
    val usableWidth = width - 22f * resources.displayMetrics.density
    val startX = 11f * resources.displayMetrics.density
    val step = usableWidth / CODE_LENGTH
    code.forEachIndexed { index, character ->
      val centerX = startX + step * (index + 0.5f)
      val centerY = height / 2f + random.nextFloat() * 5f - 2.5f
      canvas.save()
      canvas.rotate(random.nextFloat() * 12f - 6f, centerX, centerY)
      textPaint.color = if (index % 3 == 1) onSurface else primary
      canvas.drawText(character.toString(), centerX, centerY + textPaint.textSize * 0.35f, textPaint)
      canvas.restore()
    }

    hintPaint.color = primary
    canvas.drawText(
      "换",
      width - 5f * resources.displayMetrics.density,
      height - 5f * resources.displayMetrics.density,
      hintPaint,
    )
    canvas.drawArc(
      RectF(
        width - 20f * resources.displayMetrics.density,
        5f * resources.displayMetrics.density,
        width - 5f * resources.displayMetrics.density,
        height - 5f * resources.displayMetrics.density,
      ),
      -50f,
      235f,
      false,
      linePaint.apply {
        color = primary
        alpha = 120
        strokeWidth = resources.displayMetrics.density
      },
    )
  }
}

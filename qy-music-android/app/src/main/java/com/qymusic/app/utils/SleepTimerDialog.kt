package com.qymusic.app.utils

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.setPadding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.qymusic.app.R

/** 统一的睡眠定时面板：单屏选择、实时倒计时、校验失败时不关闭。 */
object SleepTimerDialog {
  fun show(context: Context, onChanged: () -> Unit = {}) {
    fun dp(value: Int)=(value*context.resources.displayMetrics.density).toInt()
    val dialog=BottomSheetDialog(context)
    val root=LinearLayout(context).apply {
      orientation=LinearLayout.VERTICAL; setPadding(dp(24)); setBackgroundResource(R.drawable.bg_settings_glass)
    }
    val title=TextView(context).apply { text="睡眠定时"; textSize=23f; setTypeface(typeface,Typeface.BOLD) }
    val state=TextView(context).apply { textSize=36f; gravity=Gravity.CENTER; setPadding(dp(12)); setTextColor(MaterialColors.getColor(this,androidx.appcompat.R.attr.colorPrimary)) }
    val help=TextView(context).apply { text="到时暂停当前播放；可随时取消。"; gravity=Gravity.CENTER; textSize=13f }
    root.addView(title); root.addView(state); root.addView(help)
    val presets=listOf(15,30,60,90)
    var selected=30
    val buttons=mutableListOf<MaterialButton>()
    val input=EditText(context).apply { hint="自定义时长（1–600 分钟）"; inputType=InputType.TYPE_CLASS_NUMBER; setSingleLine(); setText("30") }
    fun highlight() { buttons.forEachIndexed { i,b -> b.isChecked=presets[i]==selected } }
    presets.chunked(2).forEach { pair ->
      val row=LinearLayout(context).apply { setPadding(0,dp(8),0,0) }
      pair.forEach { minutes ->
        val button=MaterialButton(context).apply {
          text="$minutes 分钟"; isCheckable=true; cornerRadius=dp(18); minHeight=dp(52)
          setOnClickListener { selected=minutes; input.setText(minutes.toString()); highlight() }
        }
        buttons.add(button)
        row.addView(button,LinearLayout.LayoutParams(0,dp(58),1f).apply { marginEnd=dp(6) })
      }
      root.addView(row)
    }
    root.addView(input)
    val start=MaterialButton(context).apply { text=if(SleepTimer.isActive()) "更新定时" else "开始定时"; cornerRadius=dp(24); minHeight=dp(52) }
    val cancel=MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { text="取消当前定时"; minHeight=dp(48); isEnabled=SleepTimer.isActive() }
    root.addView(start); root.addView(cancel)
    highlight()
    start.setOnClickListener {
      val minutes=input.text.toString().toIntOrNull()
      if(minutes==null || minutes !in 1..600) { input.error="请输入 1–600 分钟"; return@setOnClickListener }
      SleepTimer.start(minutes); onChanged(); dialog.dismiss()
      Toast.makeText(context,"$minutes 分钟后暂停播放",Toast.LENGTH_SHORT).show()
    }
    cancel.setOnClickListener { SleepTimer.cancel(); onChanged(); dialog.dismiss() }
    dialog.setContentView(root)
    val handler=Handler(Looper.getMainLooper())
    val tick=object:Runnable { override fun run() {
      state.text=if(SleepTimer.isActive()) formatRemaining(SleepTimer.remainingMs()) else "今晚安心听"
      state.textSize=if(SleepTimer.isActive()) 40f else 26f
      handler.postDelayed(this,1000)
    } }
    dialog.setOnDismissListener { handler.removeCallbacks(tick) }
    dialog.show()
    dialog.findViewById<android.widget.FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)?.let {
      it.background=ColorDrawable(Color.TRANSPARENT)
      com.google.android.material.bottomsheet.BottomSheetBehavior.from(it).state=com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
    }
    handler.post(tick)
  }
  fun formatRemaining(ms:Long):String {
    val total=(ms/1000).coerceAtLeast(0)
    return if(total>=3600) String.format("%d:%02d:%02d",total/3600,total%3600/60,total%60) else String.format("%02d:%02d",total/60,total%60)
  }
}

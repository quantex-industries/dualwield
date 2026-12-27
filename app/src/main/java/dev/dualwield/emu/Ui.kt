package dev.dualwield.emu

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.TextView

const val BG = 0xFF0E1016.toInt()
const val CARD = 0xFF1A1E29.toInt()
const val ACCENT = 0xFF6C8CFF.toInt()
const val MUTED = 0xFF9AA3B8.toInt()

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.pill(text: String, onClick: (View) -> Unit) = TextView(this).apply {
    this.text = text
    textSize = 15f
    gravity = Gravity.CENTER
    setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(BG, Color.WHITE)))
    setPadding(dp(16), dp(12), dp(16), dp(12))
    fun shape(fill: Int, ring: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat(); setColor(fill); if (ring) setStroke(dp(3), Color.WHITE)
    }
    val states = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_selected), shape(ACCENT, true))
        addState(intArrayOf(android.R.attr.state_focused), shape(CARD, true))
        addState(intArrayOf(android.R.attr.state_selected), shape(ACCENT, false))
        addState(intArrayOf(), shape(CARD, false))
    }
    background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), states, null)
    isFocusable = true
    setOnClickListener(onClick)
}

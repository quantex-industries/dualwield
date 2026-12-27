package dev.dualwield.emu

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.TextView

// Light theme: dark ink on sky, aqua and white glass. Keep these in step with values/styles.xml.
/** Flat fallback for AeroBackground. */
const val BG = 0xFFD9F3FC.toInt()
const val CARD = 0xFFF2FBFF.toInt()
/** Dark enough to be used for text on AeroBackground and on glass. */
const val ACCENT = 0xFF00558C.toInt()
/** Text on AeroBackground, glass cards and glass panels. */
const val INK = 0xFF06283D.toInt()
const val INK_MUTED = 0xFF1F4A60.toInt()
const val MUTED = INK_MUTED

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/** Glossy glass button. isSelected turns it deep blue with white text; focus adds a two-tone ring. */
fun Context.pill(text: String, onClick: (View) -> Unit): TextView = TextView(this).apply {
    this.text = text
    textSize = 15f
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    gravity = Gravity.CENTER
    maxLines = 2
    ellipsize = TextUtils.TruncateAt.END
    minHeight = dp(48)
    minWidth = dp(48)
    setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(Color.WHITE, INK)))
    setPadding(dp(18), dp(10), dp(18), dp(10))
    background = GlassDrawable(resources.displayMetrics.density, GlassDrawable.Kind.PILL)
    defaultFocusHighlightEnabled = false
    isFocusable = true
    setOnClickListener(onClick)
}

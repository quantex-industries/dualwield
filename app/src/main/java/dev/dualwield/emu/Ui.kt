package dev.dualwield.emu

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.TextView

// True black, so OLED pixels switch off. Colour comes from the artwork and ACCENT. Keep in step with styles.xml.
const val BG = Color.BLACK
const val ACCENT = 0xFFFF5C7A.toInt()
const val INK = Color.WHITE
const val INK_MUTED = 0xC2FFFFFF.toInt()

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/** Inter, a variable font bundled under the SIL Open Font License. */
object Type {
    private val cache = HashMap<Int, Typeface>()
    fun of(c: Context, weight: Int, large: Boolean = false): Typeface = cache.getOrPut(weight * 2 + if (large) 1 else 0) {
        runCatching {
            Typeface.Builder(c.applicationContext.assets, "Inter.ttf")
                .setFontVariationSettings("'wght' $weight, 'opsz' ${if (large) 32 else 14}").build()
        }.getOrNull() ?: Typeface.create("sans-serif", if (weight >= 600) Typeface.BOLD else Typeface.NORMAL)
    }
}

fun Context.label(s: String, size: Float, weight: Int = 400, color: Int = INK, lines: Int = 1): TextView = TextView(this).apply {
    text = s
    textSize = size
    typeface = Type.of(context, weight, size >= 20f)
    if (size >= 20f) letterSpacing = -0.02f
    setTextColor(color)
    maxLines = lines
    ellipsize = TextUtils.TruncateAt.END
    includeFontPadding = false
}

/** Capsule button. isSelected makes it the solid white, main action. */
fun Context.pill(text: String, onClick: (View) -> Unit): TextView = label(text, 15f, 600, lines = 2).apply {
    gravity = Gravity.CENTER
    minHeight = dp(48)
    minWidth = dp(48)
    setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(BG, INK)))
    setPadding(dp(20), dp(10), dp(20), dp(10))
    background = GlassDrawable(resources.displayMetrics.density, GlassDrawable.Kind.PILL)
    defaultFocusHighlightEnabled = false
    isFocusable = true
    setOnClickListener { Feedback.give(Feedback.Kind.TAP); onClick(it) }
}

fun Window.hideBars() {
    if (Build.VERSION.SDK_INT >= 30) {
        setDecorFitsSystemWindows(false)
        insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    } else @Suppress("DEPRECATION") {
        decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
}

/** Set-up shared by everything DualWield shows on the second screen: touch works, but the controller stays with the main one. */
fun Window.lowerScreen() {
    addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
    attributes = attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
    decorView.setBackgroundColor(Color.BLACK)
    decorView.setPadding(0, 0, 0, 0)
    hideBars()
}

package dev.dualwield.emu

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Outline
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import kotlin.math.min

/** The window in the middle of the screen while a game starts and its saved shaders are prepared. */
@SuppressLint("ViewConstructor")
class Loading(c: Context, game: Store.Game) : FrameLayout(c) {
    private val state = c.label("Starting", 14f, 500, INK_MUTED).apply { gravity = Gravity.CENTER }
    private val detail = c.label("", 12f, 500, INK_MUTED).apply { gravity = Gravity.CENTER; fontFeatureSettings = "tnum" }
    private val bar = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
        progressTintList = ColorStateList.valueOf(ACCENT)
        indeterminateTintList = ColorStateList.valueOf(ACCENT)
        progressBackgroundTintList = ColorStateList.valueOf(0x40FFFFFF)
    }
    private var began = 0L
    private var first = 0
    private var preparing = false
    private var searched = false
    private val stop = c.pill("Stop and play") {}.apply { gravity = Gravity.CENTER; visibility = View.GONE }

    init {
        val icon = ImageView(c).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, c.dp(20).toFloat())
            }
        }
        Art.load(c, game) { icon.setImageBitmap(it) }
        val panel = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = c.glassPanel()
            setPadding(c.dp(24), c.dp(24), c.dp(24), c.dp(20))
            addView(icon, LinearLayout.LayoutParams(c.dp(104), c.dp(104)))
            addView(c.label(game.title, 18f, 700, lines = 2).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(14) })
            addView(state, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
            addView(bar, LinearLayout.LayoutParams(-1, c.dp(14)).apply { topMargin = c.dp(10) })
            addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
            addView(stop, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(14) })
        }
        val width = min(c.dp(320), c.resources.displayMetrics.widthPixels - c.dp(32))
        addView(panel, LayoutParams(width, -2, Gravity.CENTER))
    }

    /** All shaders of the game follow after the saved ones. That takes long, so it can be stopped. */
    fun prepare(onStop: () -> Unit) {
        preparing = true
        stop.visibility = View.VISIBLE
        stop.setOnClickListener {
            preparing = false
            stop.visibility = View.GONE
            state.text = "Saving"
            detail.text = "The game starts in a moment"
            bar.isIndeterminate = true
            onStop()
        }
        stop.requestFocus()
    }

    fun shaders(done: Int, total: Int) {
        if (done == 0) began = 0L
        if (preparing && total > 0 && done >= total && !searched) {
            searched = true
            state.text = "Looking for shaders"
            detail.text = "Reading the game's files"
            bar.isIndeterminate = true
            return
        }
        if (searched && !preparing) return
        if (total <= 0) { state.text = "First start"; detail.text = "Shaders are saved as you play"; return }
        if (done >= total) { state.text = "Starting"; detail.text = "$total shaders ready"; bar.isIndeterminate = true; return }
        val now = SystemClock.elapsedRealtime()
        if (began == 0L) { began = now; first = done }
        state.text = "Preparing shaders"
        bar.isIndeterminate = false
        bar.max = total
        bar.progress = done
        // The first few say little about the rest.
        val left = if (done - first >= 20) (now - began) * (total - done) / (done - first) / 1000 else -1
        detail.text = "$done of $total" + when {
            left < 0 -> ""
            left < 60 -> " · less than a minute left"
            else -> " · about ${(left + 59) / 60} min left"
        }
    }
}

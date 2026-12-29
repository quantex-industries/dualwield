package dev.dualwield.emu

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.min

/**
 * The Xbox button and the menu button (Start, which a game gets as well): a short press acts on release, holding it for three seconds starts or stops a clip, never both.
 * One button for the whole process, whichever window has the keys. Main thread only.
 */
object HoldButton {
    private const val HOLD = 3000L
    /** A normal press shows no ring. */
    private const val QUIET = 400L
    private val ui = Handler(Looper.getMainLooper())
    private var host: Activity? = null
    private var code = 0
    private var began = 0L
    private var full = false
    private var stops = false
    private var ring: Ring? = null

    /** Keys that open the menu and do nothing else in a game. */
    fun keys(c: Controls): Set<Int> {
        val other = Controls.Target.entries.filter { it != Controls.Target.MENU }.flatMap(c::inputs).toSet()
        return (c.inputs(Controls.Target.MENU) + "k${KeyEvent.KEYCODE_BUTTON_MODE}").filter { it[0] == 'k' && it !in other }.map { it.drop(1).toInt() }.toSet()
    }

    /** Give it every event of the button. Always true, because Android goes to its home screen if nobody takes the Xbox button. */
    fun key(a: Activity, e: KeyEvent, short: () -> Unit): Boolean {
        if (a is ClipActivity) { if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) short(); return true }
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (e.repeatCount == 0 && (code == 0 || code == e.keyCode)) {
                cancel()
                host = a; code = e.keyCode; began = System.nanoTime(); stops = Capture.recording
                ui.postDelayed(show, QUIET)
                ui.postDelayed(done, HOLD)
            }
        } else if (e.action == KeyEvent.ACTION_UP && code == e.keyCode) {
            val held = full
            // Only on release: Android's question would take the rest of the press away.
            val start = held && !stops
            if (held) clear() else cancel()
            if (!e.isCanceled) { if (!held) short() else if (start) Capture.record(a) }
        }
        return true
    }

    fun cancel() {
        val a = host
        if (ring != null && stops && !full && a != null) Capture.unpress(a)
        clear()
    }

    private fun clear() {
        ui.removeCallbacks(show)
        ui.removeCallbacks(done)
        val a = host
        ring?.let { runCatching { a?.windowManager?.removeViewImmediate(it) } }
        ring = null; host = null; code = 0; full = false
    }

    private val show = Runnable {
        val a = host ?: return@Runnable
        // Recording may have ended by itself in the meantime.
        stops = stops && Capture.recording
        if (stops) Capture.press(a, began)
        val r = Ring(a, if (stops) "Keep holding to stop" else "Keep holding to record")
        val p = WindowManager.LayoutParams(a.dp(190), a.dp(112), WindowManager.LayoutParams.TYPE_APPLICATION,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.CENTER }
        if (runCatching { a.windowManager.addView(r, p) }.isSuccess) ring = r
    }

    private val done = Runnable {
        val a = host ?: return@Runnable
        full = true
        Feedback.give(Feedback.Kind.LAUNCH)
        if (stops) {
            Capture.stop(a, began)
            ring?.let { runCatching { a.windowManager.removeViewImmediate(it) } }
            ring = null
        } else ring?.ready()
    }

    @SuppressLint("ViewConstructor")
    private class Ring(c: Context, private var text: String) : View(c) {
        private val d = resources.displayMetrics.density
        private val from = SystemClock.uptimeMillis()
        private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC0B0C10.toInt() }
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * d; color = 0x33FFFFFF }
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4 * d; color = 0x33FFFFFF }
        private val line = Paint(track).apply { color = INK; strokeCap = Paint.Cap.ROUND }
        private val red = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF3B30.toInt() }
        private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK; textSize = 13 * d; typeface = Type.of(c, 600); textAlign = Paint.Align.CENTER }
        private val box = RectF()
        private var end = false

        fun ready() { end = true; text = "Release to record"; invalidate() }

        override fun onDraw(c: Canvas) {
            box.set(d, d, width - d, height - d)
            c.drawRoundRect(box, 28 * d, 28 * d, back)
            c.drawRoundRect(box, 28 * d, 28 * d, rim)
            val x = width / 2f; val y = 44 * d; val r = 24 * d
            c.drawCircle(x, y, r, track)
            val part = if (end) 1f else min(1f, (SystemClock.uptimeMillis() - from) / (HOLD - QUIET).toFloat())
            box.set(x - r, y - r, x + r, y + r)
            c.drawArc(box, -90f, 360 * part, false, line)
            c.drawCircle(x, y, if (end) 14 * d else 8 * d, red)
            c.drawText(text, x, height - 16 * d, words)
            if (!end) postInvalidateOnAnimation()
        }
    }
}

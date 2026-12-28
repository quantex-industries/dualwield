package dev.dualwield.emu

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** A row with a switch. Left turns it off, right on, and a press the other way round. */
fun GuideBuilder.switchRow(label: String, icon: String, on: Boolean, note: String? = null, set: (Boolean) -> Unit) = line { c ->
    val v = LinearLayout(c).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = c.dp(56)
        setPadding(c.dp(14), c.dp(8), c.dp(14), c.dp(8))
        addView(ImageView(c).apply { setImageDrawable(IconDrawable(icon, INK)) }, LinearLayout.LayoutParams(c.dp(22), c.dp(22)).apply { marginEnd = c.dp(14) })
        addView(LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            addView(c.label(label, 15f, 550))
            if (note != null) addView(c.label(note, 12f, 450, INK_MUTED, 2).apply { setPadding(0, c.dp(5), 0, 0) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(GlassSwitch(c).apply { set(on, false) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(10) })
        contentDescription = "$label, ${if (on) "on" else "off"}" + if (note != null) ". $note" else ""
    }
    GuideLine(v, listOf(GuideCell(v, label, { if ((it > 0) != on) { Feedback.give(Feedback.Kind.TAP); set(!on) } }) { set(!on) }))
}

/** Small keys beside each other, all of the same width. */
internal fun GuideBuilder.keyRow(vararg keys: MenuItem) = line { c ->
    val cells = keys.map { k ->
        val v = LinearLayout(c).apply {
            gravity = Gravity.CENTER
            minimumHeight = c.dp(44)
            if (k.icon != null) addView(ImageView(c).apply { setImageDrawable(IconDrawable(k.icon, INK)) }, LinearLayout.LayoutParams(c.dp(18), c.dp(18)))
            else addView(c.label(k.label, if (k.label.length == 1) 16f else 13f, 600))
            contentDescription = k.label
        }
        GuideCell(v, "key ${k.label}", null, k.action)
    }
    GuideLine(LinearLayout(c).apply {
        cells.forEachIndexed { i, x -> addView(x.view, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = c.dp(4) }) }
    }, cells)
}

/**
 * A value on a bar, for the finger and for left and right. It draws itself again after a change, so the page need not be
 * built again while a finger is on it.
 */
@SuppressLint("ViewConstructor")
internal open class GuideSlider(c: Context, private val label: String, icon: String, private val least: Int, private val most: Int,
    private val get: () -> Int, private val set: (Int) -> Unit) : View(c) {
    private val d = resources.displayMetrics.density
    private val symbol = IconDrawable(icon, INK)
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK; textSize = 15 * resources.displayMetrics.scaledDensity; typeface = Type.of(c, 550) }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK_MUTED; textSize = 13 * resources.displayMetrics.scaledDensity; typeface = Type.of(c, 450); textAlign = Paint.Align.RIGHT }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
    private val full = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK }
    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private var from = 0f
    protected var held = false
        private set

    init { contentDescription = label }

    private val range get() = max(1, most - least)
    private val start get() = 50 * d
    private val end get() = width - 24 * d
    fun percent() = ((get() - least) * 100f / range).roundToInt().coerceIn(0, 100)

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (76 * d).toInt())

    override fun onDraw(c: Canvas) {
        symbol.setBounds((14 * d).toInt(), (height / 2 - 11 * d).toInt(), (36 * d).toInt(), (height / 2 + 11 * d).toInt())
        symbol.draw(c)
        c.drawText(label, start, 29 * d, name)
        c.drawText("${percent()}%", width - 16 * d, 29 * d, number)
        val y = 52 * d; val r = 4 * d
        val x = start + (end - start) * ((get() - least).toFloat() / range).coerceIn(0f, 1f)
        c.drawRoundRect(start - r, y - r, end + r, y + r, r, r, track)
        c.drawRoundRect(start - r, y - r, x + r, y + r, r, r, full)
        c.drawCircle(x, y, 9 * d, knob)
    }

    /** One step of a controller or a screen reader. */
    open fun step(by: Int) = to(get() + by * max(1, range / 20))

    /** The finger is gone. */
    protected open fun released() {}

    private fun to(v: Int) {
        val old = get()
        val new = v.coerceIn(least, most)
        if (new == old) return
        set(new)
        Feedback.give(Feedback.Kind.MOVE)
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        fun follow() = to(least + ((e.x - start) / max(1f, end - start) * range).roundToInt())
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { from = e.x; held = false }
            MotionEvent.ACTION_MOVE -> {
                // Until the finger clearly moves sideways, the page may still scroll.
                if (!held && abs(e.x - from) > slop) { held = true; parent?.requestDisallowInterceptTouchEvent(true) }
                if (held) follow()
            }
            MotionEvent.ACTION_UP -> { if (held || from >= start - 12 * d) follow(); held = false; released() }
            MotionEvent.ACTION_CANCEL -> { held = false; released() }
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(i: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(i)
        i.className = "android.widget.SeekBar"
        @Suppress("DEPRECATION")
        i.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, percent().toFloat())
        i.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        i.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { step(1); true }
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { step(-1); true }
        else -> super.performAccessibilityAction(action, args)
    }
}

/** The symbol of a game in a list. */
internal fun Sys.symbol() = when (this) {
    Sys.NDS, Sys.GBA, Sys.SWITCH, Sys.SWITCH2 -> "handheld"
    Sys.N64 -> "gamepad"
    else -> "disc"
}

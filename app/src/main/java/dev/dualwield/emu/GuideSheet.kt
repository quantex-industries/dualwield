package dev.dualwield.emu

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.math.max

/**
 * One page of the second column of the [PauseGuide], for example a chat. [fill] runs again when [stamp] has changed, or always
 * after news if there is no [stamp].
 * [tail]: stays at the end, where the newest message is. [shown] says when the page comes and goes.
 */
class GuideSheet(val title: () -> String, val detail: () -> String? = { null }, val tail: Boolean = false, val stamp: () -> Any? = { Any() },
    val shown: (Boolean) -> Unit = {}, val fill: SheetBuilder.() -> Unit)

interface SheetBuilder {
    fun text(s: String)
    fun view(v: View, p: LinearLayout.LayoutParams)
    /** In the list. */
    fun row(item: MenuItem)
    /** Buttons beside each other that stay at the bottom. */
    fun foot(vararg items: MenuItem)
}

/** The glass of the guide's columns. */
internal open class GlassPane(c: Context, below: Boolean) : LinearLayout(c) {
    private val d = resources.displayMetrics.density
    private val corner = if (below) 0f else 28 * d
    private val glass = FrostedGlass(c, 0xFF2A2F3A.toInt(), 0.10f, 0.20f)
    private var ready = false
    private val box = RectF()
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0141518.toInt() }
    private val veil = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (below) 0x59000000 else 0x4D0A0B0E }

    init { orientation = VERTICAL; setWillNotDraw(false); isClickable = true; isFocusable = false }

    fun glaze(f: Frost, w: Int, h: Int) {
        if (w > 0 && h > 0) { glass.set(f, w, h); ready = true }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        box.set(0f, 0f, width.toFloat(), height.toFloat())
        if (!ready) c.drawRoundRect(box, corner, corner, solid) else glass.draw(c, box, corner, left.toFloat(), top.toFloat())
        c.drawRoundRect(box, corner, corner, veil)
    }
}

internal fun guideLook(v: View, on: Boolean) {
    val d = v.resources.displayMetrics.density
    v.background = GradientDrawable().apply { cornerRadius = 15 * d; setColor(if (on) 0x3DFFFFFF else 0x14FFFFFF); if (on) setStroke((2.5f * d).toInt(), INK) }
}

/** Shows a [GuideSheet]. Like the guide it never has Android's focus, and gets its keys through [move] and [press]. */
@SuppressLint("ViewConstructor")
internal class SheetView(c: Context, private val below: Boolean, private val back: () -> Unit) : GlassPane(c, below), SheetBuilder {
    private class Cell(val view: View, val key: String, val inside: Boolean, val act: () -> Unit)

    private var sheet: GuideSheet? = null
    private var stamp: Any? = null
    private val lines = ArrayList<List<Cell>>()
    private var line = 0
    private var col = 0
    private var ring = false

    private val title = c.label("", 18f, 700)
    private val detail = c.label("", 12f, 500, INK_MUTED)
    private val list = LinearLayout(c).apply { orientation = VERTICAL; clipChildren = false; clipToPadding = false }
    private val scroll = ScrollView(c).apply {
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(c.dp(18))
        overScrollMode = OVER_SCROLL_NEVER
        isFocusable = false
        clipToPadding = false
        setPadding(c.dp(16), c.dp(4), c.dp(16), c.dp(10))
        addView(list, LayoutParams(-1, -2))
    }
    private val foot = LinearLayout(c).apply { orientation = VERTICAL; setPadding(c.dp(16), c.dp(4), c.dp(16), c.dp(14)) }

    init {
        addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(c.dp(10), c.dp(12), c.dp(20), c.dp(8))
            addView(ImageView(c).apply {
                setImageDrawable(IconDrawable("back", INK))
                setPadding(c.dp(11), c.dp(11), c.dp(11), c.dp(11))
                contentDescription = "Back"
                isFocusable = false
                setOnClickListener { back() }
            }, LayoutParams(c.dp(44), c.dp(44)))
            addView(LinearLayout(c).apply {
                orientation = VERTICAL
                addView(title.apply { isAccessibilityHeading = true })
                addView(detail.apply { setPadding(0, c.dp(5), 0, 0) })
            }, LayoutParams(0, -2, 1f).apply { marginStart = c.dp(4) })
        })
        addView(scroll, LayoutParams(-1, 0, 1f))
        addView(foot, LayoutParams(-1, -2))
    }

    fun show(s: GuideSheet) {
        sheet = s
        lines.clear(); line = 0; col = 0
        scroll.scrollTo(0, 0)
        build(s, true)
    }

    /** After news from the network. */
    fun update() { sheet?.let { if (it.stamp() != stamp) build(it, false) } }

    private fun build(s: GuideSheet, fresh: Boolean) {
        val key = lines.getOrNull(line)?.getOrNull(col)?.key
        val end = fresh || !scroll.canScrollVertically(1)
        val toEnd = list.height - scroll.scrollY
        stamp = s.stamp()
        lines.clear(); list.removeAllViews(); foot.removeAllViews()
        title.text = s.title()
        detail.text = s.detail()
        detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
        s.fill(this)
        if (lines.getOrNull(line)?.getOrNull(col)?.key != key) lines.forEachIndexed { i, l -> l.forEachIndexed { k, x -> if (key != null && x.key == key) { line = i; col = k } } }
        line = line.coerceIn(0, max(0, lines.size - 1))
        col = col.coerceIn(0, max(0, (lines.getOrNull(line)?.size ?: 1) - 1))
        mark(ring)
        if (s.tail) viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                viewTreeObserver.removeOnPreDrawListener(this)
                scroll.scrollTo(0, if (end) list.height else list.height - toEnd)
                return true
            }
        })
    }

    override fun text(s: String) {
        list.addView(context.label(s, 14f, 400, 0xE6FFFFFF.toInt(), Int.MAX_VALUE).apply { setLineSpacing(0f, 1.25f); setPadding(context.dp(6), context.dp(4), context.dp(6), context.dp(10)) })
    }

    override fun view(v: View, p: LayoutParams) = list.addView(v, p)

    override fun row(item: MenuItem) {
        val c = context
        val v = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = c.dp(if (below) 58 else 50)
            setPadding(c.dp(14), c.dp(8), c.dp(14), c.dp(8))
            item.icon?.let { addView(ImageView(c).apply { setImageDrawable(IconDrawable(it, INK)) }, LayoutParams(c.dp(22), c.dp(22)).apply { marginEnd = c.dp(14) }) }
            addView(c.label(item.label, 15f, 550, lines = 2), LayoutParams(0, -2, 1f))
            if (item.value != null) addView(c.label(item.value, 13f, 450, INK_MUTED).apply { gravity = Gravity.END; maxWidth = c.dp(150) }, LayoutParams(-2, -2).apply { marginStart = c.dp(10) })
        }
        lines += listOf(cell(v, item, true))
        list.addView(v, LayoutParams(-1, -2).apply { bottomMargin = c.dp(6) })
    }

    override fun foot(vararg items: MenuItem) {
        val c = context
        val bar = LinearLayout(c).apply { gravity = Gravity.CENTER }
        lines += items.mapIndexed { i, item ->
            val v = LinearLayout(c).apply {
                gravity = Gravity.CENTER
                minimumHeight = c.dp(if (below) 56 else 46)
                setPadding(c.dp(10), c.dp(8), c.dp(10), c.dp(8))
                item.icon?.let { addView(ImageView(c).apply { setImageDrawable(IconDrawable(it, INK)) }, LayoutParams(c.dp(20), c.dp(20)).apply { marginEnd = c.dp(9) }) }
                addView(c.label(item.label, 14f, 600))
            }
            bar.addView(v, LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = c.dp(8) })
            cell(v, item, false)
        }
        foot.addView(bar, LayoutParams(-1, -2).apply { topMargin = c.dp(6) })
    }

    private fun cell(v: View, item: MenuItem, inside: Boolean): Cell {
        v.isFocusable = false
        v.setOnClickListener { Feedback.give(Feedback.Kind.TAP); item.action() }
        guideLook(v, false)
        return Cell(v, item.label, inside, item.action)
    }

    fun mark(on: Boolean) {
        ring = on
        lines.forEachIndexed { i, l -> l.forEachIndexed { k, x -> guideLook(x.view, on && i == line && k == col) } }
    }

    fun press() { lines.getOrNull(line)?.getOrNull(col)?.let { Feedback.give(Feedback.Kind.TAP); it.act() } }

    /** False if there is nothing more at the left, so the list beside this can have the keys again. */
    fun move(code: Int): Boolean {
        val dx = when (code) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; else -> 0 }
        if (dx != 0) {
            if (col + dx !in (lines.getOrNull(line)?.indices ?: IntRange.EMPTY)) return dx > 0
            col += dx
        } else {
            val dy = if (code == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
            val to = lines.getOrNull(line + dy)
            // Past the last button the text moves.
            if (to == null) { scroll.smoothScrollBy(0, dy * context.dp(90)); return true }
            line += dy
            col = col.coerceIn(0, to.size - 1)
        }
        Feedback.give(Feedback.Kind.MOVE)
        mark(true)
        val x = lines[line][col]
        if (x.inside) {
            val r = Rect(0, 0, x.view.width, x.view.height)
            scroll.offsetDescendantRectToMyCoords(x.view, r)
            val gap = context.dp(14); val y = scroll.scrollY
            if (r.top - gap < y) scroll.smoothScrollTo(0, max(0, r.top - gap)) else if (r.bottom + gap > y + scroll.height) scroll.smoothScrollTo(0, r.bottom + gap - scroll.height)
        }
        return true
    }

    fun page(up: Boolean) = scroll.smoothScrollBy(0, (if (up) -1 else 1) * scroll.height * 3 / 4)
}

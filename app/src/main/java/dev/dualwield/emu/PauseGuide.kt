package dev.dualwield.emu

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.BatteryManager
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One section of the [PauseGuide]. [build] runs again after every change. */
class GuideTab(val name: String, val icon: String, val build: GuideBuilder.() -> Unit)

/** A picture of 16:9 in the guide. [badge]: a short text in its corner, such as the length of a clip. [name] is read out. */
class GuideTile(val badge: String?, val name: String, val load: (ImageView) -> Unit, val act: () -> Unit)

interface GuideBuilder {
    fun heading(text: String)
    fun note(text: String)
    fun row(item: MenuItem)
    /** What is being played, large. */
    fun header(game: Store.Game)
    fun game(g: Store.Game, value: String?, act: () -> Unit)
    /** Symbols in a row at the very bottom, which stays there while the list scrolls. */
    fun dock(items: List<MenuItem>)
    /** Shows another page in place of this one. B comes back. */
    fun page(title: String, build: GuideBuilder.() -> Unit)
    fun slot(n: Int, s: Save?, load: () -> Unit, save: () -> Unit)
    fun layouts(now: DsLayout, pick: (DsLayout) -> Unit)
    /** Pictures side by side. [large]: fewer in a line. */
    fun tiles(items: List<GuideTile>, large: Boolean = false)
    fun rebuild()
    /** Like [rebuild], for a page that now shows something else: begins at its top. */
    fun restart()
}

/**
 * The pause screen. With one screen it is a panel at the left with the paused game beside it, in the manner of the Xbox
 * Series X guide: sections in a row of symbols on top, a list below, and the buttons at the bottom. With [below] it fills
 * the lower screen with larger targets for the thumbs. The view never has Android's focus: the game screen passes all
 * keys to [key], because the lower screen can not get any.
 */
@SuppressLint("ViewConstructor")
class PauseGuide(c: Context, private val below: Boolean, private val tabs: List<GuideTab>, start: Int, private val close: () -> Unit) : FrameLayout(c), GuideBuilder {
    private class Cell(val view: View, val act: () -> Unit)

    private val d = resources.displayMetrics.density
    var tab = start.coerceIn(0, tabs.size - 1)
        private set
    private val rows = ArrayList<List<Cell>>()
    private var row = 0
    private var col = 0
    private var ring = true
    private var armed = 0
    private var left = false
    private var still: Bitmap? = null
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)
    private val whole = RectF()

    private val glass = FrostedGlass(c, 0xFF2A2F3A.toInt(), 0.10f, 0.20f)
    private var frost: Frost? = null
    private val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
    private val scroll = ScrollView(c).apply {
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(c.dp(18))
        overScrollMode = OVER_SCROLL_NEVER
        isFocusable = false
        clipToPadding = false
        setPadding(c.dp(16), c.dp(6), c.dp(16), c.dp(10))
        addView(list, LayoutParams(-1, -2))
    }
    private val heads = tabs.mapIndexed { i, t ->
        LinearLayout(c).apply {
            gravity = Gravity.CENTER
            (if (below) 19 else 22).let { addView(ImageView(c), LinearLayout.LayoutParams(c.dp(it), c.dp(it))) }
            if (below) addView(c.label(t.name, 13f, 600), LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(6) })
            contentDescription = t.name
            setOnClickListener { if (i != tab) turn(i) }
            isFocusable = false
        }
    }
    private val name = c.label("", 20f, 750)
    private val foot = LinearLayout(c).apply { gravity = Gravity.CENTER; clipChildren = false; setPadding(c.dp(14), c.dp(6), c.dp(14), c.dp(12)) }
    private val hints = LinearLayout(c)
    private val pages = ArrayList<GuideTab>()
    private val corner = status()
    private val pane = object : LinearLayout(c) {
        private val box = RectF()
        private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0141518.toInt() }
        private val veil = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (below) 0x59000000 else 0x4D0A0B0E }
        override fun onDraw(c: Canvas) {
            box.set(0f, 0f, width.toFloat(), height.toFloat())
            val r = if (below) 0f else 28 * d
            if (frost == null) c.drawRoundRect(box, r, r, solid) else glass.draw(c, box, r, this.left.toFloat(), top.toFloat())
            c.drawRoundRect(box, r, r, veil)
        }
    }

    init {
        setWillNotDraw(false)
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        accessibilityPaneTitle = "Paused"
        pane.apply {
            orientation = LinearLayout.VERTICAL
            setWillNotDraw(false)
            isClickable = true
            isFocusable = false
            if (below) addView(status().apply { gravity = Gravity.END; setPadding(c.dp(20), c.dp(14), c.dp(20), 0) }, LinearLayout.LayoutParams(-1, -2))
            addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(c.dp(12), c.dp(12), c.dp(12), c.dp(if (below) 10 else 2))
                if (!below) addView(hint("L1"))
                for (h in heads) addView(h, LinearLayout.LayoutParams(0, c.dp(46), 1f).apply { setMargins(c.dp(3), 0, c.dp(3), 0) })
                if (!below) addView(hint("R1"))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(name.apply { setPadding(c.dp(24), c.dp(14), c.dp(20), c.dp(4)); isAccessibilityHeading = true })
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(foot, LinearLayout.LayoutParams(-1, -2))
            if (!below) addView(hints.apply {
                gravity = Gravity.CENTER
                setPadding(c.dp(16), c.dp(8), c.dp(16), c.dp(12))
                for ((k, v) in listOf("A" to "Select", "B" to "Back")) {
                    addView(c.label(k, 11f, 750, BG).apply {
                        gravity = Gravity.CENTER
                        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(INK) }
                    }, LinearLayout.LayoutParams(c.dp(19), c.dp(19)).apply { marginStart = c.dp(12) })
                    addView(c.label(v, 12f, 500, INK_MUTED), LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(6) })
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        addView(pane)
        if (!below) addView(corner, LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, c.dp(16), c.dp(24), 0) })
        alpha = 0f
        rebuild()
        // A moment of time for the blurred picture, but the screen comes also without it.
        postDelayed({ appear() }, 250)
    }

    private fun hint(s: String) = context.label(s, 11f, 700, INK_MUTED).apply {
        gravity = Gravity.CENTER
        background = GradientDrawable().apply { cornerRadius = 7 * d; setColor(0x1FFFFFFF) }
        setPadding(context.dp(7), context.dp(5), context.dp(7), context.dp(5))
    }

    /** Tiny, in the top right corner: the time, the microphone and the battery. */
    private fun status() = LinearLayout(context).apply {
        val c = context
        gravity = Gravity.CENTER_VERTICAL
        addView(TextClock(c).apply { textSize = 12f; typeface = Type.of(c, 600); setTextColor(INK); includeFontPadding = false })
        // DualWield has no voice chat yet and never listens.
        addView(ImageView(c).apply { setImageDrawable(IconDrawable("mic_off", INK)); contentDescription = "Microphone off" }, LinearLayout.LayoutParams(c.dp(15), c.dp(15)).apply { marginStart = c.dp(10) })
        val v = c.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (v in 1..100) addView(c.label("$v%", 12f, 600), LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(10) })
    }

    override fun header(game: Store.Game) {
        half = null
        val c = context
        list.addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(c.dp(6), c.dp(4), c.dp(6), c.dp(12))
            addView(CoverView(c, 10).apply { show(game) }, LinearLayout.LayoutParams(c.dp(46), c.dp(46)))
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(c.label(game.title, 16f, 700))
                val s = PlayTime.seconds(c, game)
                addView(c.label(if (s >= 60) "${game.system.label} · ${PlayTime.text(s)}" else game.system.label, 12f, 500, INK_MUTED).apply { setPadding(0, c.dp(5), 0, 0) })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = c.dp(12) })
        })
    }

    override fun game(g: Store.Game, value: String?, act: () -> Unit) = line(MenuItem(g.title, value, null, act), CoverView(context, 7).apply { show(g) })

    override fun dock(items: List<MenuItem>) {
        val c = context
        val cells = items.map { m ->
            cell(FrameLayout(c).apply {
                addView(ImageView(c).apply { setImageDrawable(IconDrawable(m.icon ?: "info", INK)) }, FrameLayout.LayoutParams(c.dp(22), c.dp(22), Gravity.CENTER))
                // What waits there, for example the number of notifications.
                if (m.value != null) addView(c.label(m.value, 10f, 750, BG).apply {
                    gravity = Gravity.CENTER
                    minWidth = c.dp(16); minHeight = c.dp(16)
                    background = GradientDrawable().apply { cornerRadius = 8 * d; setColor(ACCENT) }
                }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, c.dp(5), c.dp(8), 0) })
                contentDescription = listOfNotNull(m.label, m.value).joinToString(", ")
            }, m.action)
        }
        foot.removeAllViews()
        cells.forEachIndexed { i, x -> foot.addView(x.view, LinearLayout.LayoutParams(0, c.dp(if (below) 58 else 46), 1f).apply { if (i > 0) marginStart = c.dp(6) }) }
        docked = cells
    }
    private var docked: List<Cell>? = null

    override fun page(title: String, build: GuideBuilder.() -> Unit) {
        pages += GuideTab(title, "", build)
        turned()
    }

    // ------------------------------------------------------------ picture

    /** [f]: the blurred game for the glass. [picture]: the game itself, for when it can not draw while it is paused. */
    internal fun behind(f: Frost, picture: Bitmap?) {
        frost = f
        still = picture
        glaze()
        appear()
    }

    private fun glaze() {
        val f = frost ?: return
        if (width > 0 && height > 0) glass.set(f, width, height)
        pane.invalidate()
        invalidate()
    }

    private var shown = false
    private fun appear() {
        if (shown || left) return
        shown = true
        Feedback.give(Feedback.Kind.OPEN)
        if (!below) pane.translationX = -60 * d
        animate().alpha(1f).setDuration(170).start()
        pane.animate().translationX(0f).setDuration(280).setInterpolator(DecelerateInterpolator(2.2f)).start()
    }

    fun leave(now: Boolean, done: () -> Unit) {
        if (left) return
        left = true
        if (now || !shown) { done(); return }
        Feedback.give(Feedback.Kind.BACK)
        if (!below) pane.animate().translationX(-60 * d).setDuration(150).start()
        animate().alpha(0f).setDuration(150).withEndAction(done).start()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        glaze()
    }

    override fun onMeasure(w: Int, h: Int) {
        val ww = MeasureSpec.getSize(w)
        val gap = context.dp(12)
        // Clear of a camera hole at the short side.
        val cut = if (below) 0 else rootWindowInsets?.displayCutout?.safeInsetLeft ?: 0
        // Upright, the bars of the system stay visible.
        @Suppress("DEPRECATION") val top = if (below) 0 else rootWindowInsets?.systemWindowInsetTop ?: 0
        @Suppress("DEPRECATION") val end = if (below) 0 else rootWindowInsets?.systemWindowInsetBottom ?: 0
        pane.layoutParams = (pane.layoutParams as LayoutParams).apply {
            width = if (below) -1 else min(context.dp(372), ww - 2 * gap - cut)
            height = -1
            if (below) setMargins(0, 0, 0, 0) else setMargins(gap + cut, max(gap, top), gap, max(gap, end))
        }
        // Where the bar of the system is visible, it already shows the time and the battery.
        corner.visibility = if (top > 0) GONE else VISIBLE
        super.onMeasure(w, h)
    }

    override fun onDraw(c: Canvas) {
        if (below) { c.drawColor(BG); return }
        still?.let { whole.set(0f, 0f, width.toFloat(), height.toFloat()); c.drawBitmap(it, null, whole, picture) }
        // Darker where the panel is, so the game stays visible beside it.
        if (shade.shader == null) shade.shader = LinearGradient(0f, 0f, width.toFloat(), 0f, intArrayOf(0xB3000000.toInt(), 0x59000000, 0x26000000), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shade)
    }
    private val shade = Paint(Paint.DITHER_FLAG)

    // ------------------------------------------------------------ content

    private fun turn(i: Int) {
        tab = (i + tabs.size) % tabs.size
        pages.clear()
        Feedback.give(Feedback.Kind.TAB)
        turned()
    }

    private fun back() {
        if (pages.isEmpty()) { close(); return }
        pages.removeAt(pages.size - 1)
        Feedback.give(Feedback.Kind.BACK)
        turned()
    }

    private fun turned() {
        row = 0; col = 0
        scroll.scrollTo(0, 0)
        rebuild()
        list.alpha = 0.2f
        list.animate().alpha(1f).setDuration(180).start()
    }

    override fun rebuild() {
        if (left) return
        rows.clear()
        list.removeAllViews()
        half = null
        docked = null
        val now = pages.lastOrNull() ?: tabs[tab]
        now.build(this)
        docked?.let { rows += it }
        foot.visibility = if (docked != null) VISIBLE else GONE
        hints.visibility = if (docked == null) VISIBLE else GONE
        name.text = now.name
        // The first page needs the room, and says itself what it is.
        name.visibility = if (tab == 0 && pages.isEmpty()) GONE else VISIBLE
        heads.forEachIndexed { i, h ->
            val on = i == tab
            h.isSelected = on
            h.background = GradientDrawable().apply { cornerRadius = 14 * d; setColor(if (on) INK else 0x14FFFFFF) }
            (h.getChildAt(0) as ImageView).setImageDrawable(IconDrawable(tabs[i].icon, if (on) BG else INK))
            (h.getChildAt(1) as? android.widget.TextView)?.setTextColor(if (on) BG else INK)
        }
        row = row.coerceIn(0, max(0, rows.size - 1))
        col = col.coerceIn(0, max(0, (rows.getOrNull(row)?.size ?: 1) - 1))
        mark()
    }

    override fun heading(text: String) {
        half = null
        list.addView(context.label(text, 13f, 650, INK_MUTED).apply { setPadding(context.dp(8), context.dp(12), 0, context.dp(8)); isAccessibilityHeading = true })
    }

    override fun note(text: String) {
        half = null
        list.addView(context.label(text, 13f, 400, INK_MUTED, 6).apply { setLineSpacing(0f, 1.25f); setPadding(context.dp(8), context.dp(12), context.dp(8), context.dp(8)) })
    }

    /** On the lower screen two items share a line. This is the line that still has room. */
    private var half: LinearLayout? = null

    override fun row(item: MenuItem) = line(item, null)

    private fun line(item: MenuItem, cover: CoverView?) {
        val c = context
        val v = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            // Home, the library and four games have to fit above the dock.
            val low = !below && tab == 0 && pages.isEmpty()
            minimumHeight = c.dp(if (below) 66 else if (low) 45 else 52)
            (if (low) 5 else 8).let { setPadding(c.dp(14), c.dp(it), c.dp(14), c.dp(it)) }
            cover?.let { addView(it, LinearLayout.LayoutParams(c.dp(if (below) 44 else 32), c.dp(if (below) 44 else 32)).apply { marginEnd = c.dp(if (below) 12 else 9); if (!below) marginStart = -c.dp(5) }) }
            item.icon?.let { addView(ImageView(c).apply { setImageDrawable(IconDrawable(it, INK)) }, LinearLayout.LayoutParams(c.dp(22), c.dp(22)).apply { marginEnd = c.dp(14) }) }
            if (below) addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(c.label(item.label, 15f, 600, lines = 2))
                if (item.value != null) addView(c.label(item.value, 13f, 450, INK_MUTED).apply { setPadding(0, c.dp(5), 0, 0) })
            }, LinearLayout.LayoutParams(0, -2, 1f)) else {
                addView(c.label(item.label, 15f, 550, lines = 2), LinearLayout.LayoutParams(0, -2, 1f))
                if (item.value != null) addView(c.label(item.value, 13f, 450, INK_MUTED, 2).apply { gravity = Gravity.END; maxWidth = c.dp(140) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(10) })
            }
        }
        val cell = cell(v, item.action)
        val open = half
        if (below && open != null) {
            open.addView(v, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = c.dp(8) })
            open.removeViewAt(1)
            // Both as high as the higher one.
            open.getChildAt(0).layoutParams.height = -1
            half = null
            rows[rows.size - 1] = rows.last() + cell
            return
        }
        rows += listOf(cell)
        if (!below) { list.addView(v, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(6) }); return }
        half = LinearLayout(c).apply {
            clipChildren = false
            addView(v, LinearLayout.LayoutParams(0, -2, 1f))
            addView(View(c), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = c.dp(8) })
        }.also { list.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(8) }) }
    }

    override fun slot(n: Int, s: Save?, load: () -> Unit, save: () -> Unit) {
        half = null
        val c = context
        fun button(text: String, act: () -> Unit) = cell(c.label(text, 14f, 650).apply {
            gravity = Gravity.CENTER
            minWidth = c.dp(58); minHeight = c.dp(42)
            contentDescription = "$text, slot $n"
        }, act)
        val cells = listOfNotNull(if (s != null) button("Load", load) else null, button("Save", save))
        rows += cells
        list.addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(CoverView(c, 9).apply {
                if (s?.picture != null) show(s) else if (s != null) show(s.game)
            }, LinearLayout.LayoutParams(c.dp(86), c.dp(48)))
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(c.label("Slot $n", 15f, 600))
                addView(c.label(s?.age ?: "Empty", 12f, 450, INK_MUTED, 2).apply { setPadding(0, c.dp(4), 0, 0) })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = c.dp(12) })
            for (b in cells) addView(b.view, LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(6) })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(8) })
    }

    override fun layouts(now: DsLayout, pick: (DsLayout) -> Unit) {
        half = null
        val c = context
        for (part in DsLayout.entries.chunked(3)) {
            val cells = part.map { l ->
                cell(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(c.dp(6), c.dp(10), c.dp(6), c.dp(9))
                    addView(Sketch(c, l, l == now), LinearLayout.LayoutParams(c.dp(70), c.dp(38)))
                    addView(c.label(l.label, 12f, 600, if (l == now) ACCENT else INK).apply { setPadding(0, c.dp(7), 0, 0) }, LinearLayout.LayoutParams(-2, -2))
                    contentDescription = if (l == now) "${l.label}, chosen" else l.label
                }) { pick(l) }
            }
            rows += cells
            list.addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER
                cells.forEachIndexed { i, x -> addView(x.view, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = c.dp(6) }) }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(6) })
        }
    }

    override fun tiles(items: List<GuideTile>, large: Boolean) {
        half = null
        val c = context
        val n = (if (below) 3 else 2) - if (large) 1 else 0
        for (part in items.chunked(n)) {
            val cells = part.map { t -> cell(Tile(c, t), t.act) }
            rows += cells
            list.addView(LinearLayout(c).apply {
                for (i in 0 until n) addView(cells.getOrNull(i)?.view ?: View(c), LinearLayout.LayoutParams(0, if (i < cells.size) -2 else 1, 1f).apply { if (i > 0) marginStart = c.dp(6) })
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(6) })
        }
    }

    override fun restart() {
        row = 0; col = 0
        scroll.scrollTo(0, 0)
        rebuild()
    }

    private class Tile(c: Context, t: GuideTile) : FrameLayout(c) {
        init {
            val m = c.dp(5)
            setPadding(m, m, m, m)
            contentDescription = t.name
            addView(ImageView(c).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0x1FFFFFFF)
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, c.dp(11).toFloat())
                }
                t.load(this)
            }, LayoutParams(-1, -1))
            if (t.badge != null) addView(c.label(t.badge, 11f, 650).apply {
                background = GradientDrawable().apply { cornerRadius = c.dp(7).toFloat(); setColor(0xB3000000.toInt()) }
                setPadding(c.dp(7), c.dp(4), c.dp(7), c.dp(4))
            }, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, c.dp(6), c.dp(6)) })
        }

        override fun onMeasure(w: Int, h: Int) {
            val inside = MeasureSpec.getSize(w) - paddingLeft - paddingRight
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(inside * 9 / 16 + paddingTop + paddingBottom, MeasureSpec.EXACTLY))
        }
    }

    /** A small drawing of a screen layout. */
    private class Sketch(c: Context, private val l: DsLayout, on: Boolean) : View(c) {
        private val d = resources.displayMetrics.density
        private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * d; color = if (on) ACCENT else 0x80FFFFFF.toInt() }
        private val first = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (on) ACCENT else 0xB3FFFFFF.toInt() }
        private val second = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x59FFFFFF }
        private val r = RectF()

        /** All in hundredths of the inside. */
        private fun part(c: Canvas, x0: Int, y0: Int, x1: Int, y1: Int, p: Paint) {
            val m = 4 * d; val w = (width - 2 * m) / 100; val h = (height - 2 * m) / 100
            r.set(m + x0 * w, m + y0 * h, m + x1 * w, m + y1 * h)
            c.drawRoundRect(r, 2 * d, 2 * d, p)
        }

        override fun onDraw(c: Canvas) {
            r.set(d, d, width - d, height - d)
            c.drawRoundRect(r, 5 * d, 5 * d, frame)
            when (l) {
                DsLayout.SIDE -> { part(c, 0, 10, 48, 90, first); part(c, 52, 10, 100, 90, second) }
                DsLayout.STACKED -> { part(c, 30, 0, 70, 47, first); part(c, 30, 53, 70, 100, second) }
                DsLayout.LARGE -> { part(c, 0, 0, 66, 100, first); part(c, 71, 27, 100, 73, second) }
                DsLayout.ONE -> part(c, 0, 0, 100, 100, first)
                DsLayout.BLEND -> {
                    part(c, 0, 0, 100, 100, first)
                    // Softer and softer towards the edge.
                    for (i in 0..5) part(c, 52 + i * 3, 42 + i * 4, 98 - i * 3, 96 - i * 4, soft)
                }
            }
        }
        private val soft = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40101014 }
    }

    private fun cell(v: View, act: () -> Unit): Cell {
        val cell = Cell(v, act)
        v.isFocusable = false
        v.setOnClickListener { Feedback.give(Feedback.Kind.TAP); if (!left) act() }
        look(v, false)
        return cell
    }

    private fun look(v: View, on: Boolean) {
        v.background = GradientDrawable().apply { cornerRadius = 15 * d; setColor(if (on) 0x3DFFFFFF else 0x14FFFFFF); if (on) setStroke((2.5f * d).toInt(), INK) }
    }

    private fun mark() { rows.forEachIndexed { i, r -> r.forEachIndexed { k, x -> look(x.view, ring && i == row && k == col) } } }

    // ------------------------------------------------------------ input

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && ring) { ring = false; mark() }
        return super.dispatchTouchEvent(e)
    }

    /** A tap on the game goes back to it. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP && !below && shown && !left) close()
        return true
    }

    private fun move(dy: Int, dx: Int) {
        if (!ring) { ring = true; mark(); return }
        val to = row + dy
        val line = rows.getOrNull(to) ?: return
        if (dx != 0) { if (col + dx !in line.indices) return; col += dx }
        else {
            // The nearest one above or below, because lines have different numbers of items.
            val x = middle(rows[row][min(col, rows[row].size - 1)].view)
            row = to
            col = line.indices.minByOrNull { abs(middle(line[it].view) - x) } ?: 0
        }
        Feedback.give(Feedback.Kind.MOVE)
        mark()
        val v = rows[row][col].view
        if (rows[row] === docked) return
        val r = Rect(0, 0, v.width, v.height)
        scroll.offsetDescendantRectToMyCoords(v, r)
        val gap = context.dp(if (row == 0) 60 else 14)
        val y = scroll.scrollY
        if (r.top - gap < y) scroll.smoothScrollTo(0, max(0, r.top - gap)) else if (r.bottom + gap > y + scroll.height) scroll.smoothScrollTo(0, r.bottom + gap - scroll.height)
    }

    private fun middle(v: View): Int { val r = Rect(0, 0, v.width, v.height); offsetDescendantRectToMyCoords(v, r); return r.centerX() }

    /** Volume keys and the like are left to the system. */
    fun key(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        when (val code = e.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_MODE -> {
                // On release, and only for a press that began here: the press that opened the screen must not close it.
                if (down) { if (e.repeatCount == 0) armed = code }
                else if (armed == code) {
                    armed = 0
                    if (e.isCanceled || left) return true
                    if (code == KeyEvent.KEYCODE_BUTTON_B || code == KeyEvent.KEYCODE_BACK) back()
                    else if (code == KeyEvent.KEYCODE_BUTTON_START || code == KeyEvent.KEYCODE_BUTTON_MODE) close()
                    else if (!ring) { ring = true; mark() } else rows.getOrNull(row)?.getOrNull(col)?.let { Feedback.give(Feedback.Kind.TAP); it.act() }
                }
            }
            KeyEvent.KEYCODE_DPAD_UP -> if (down) move(-1, 0)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) move(1, 0)
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) move(0, -1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) move(0, 1)
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> if (down && e.repeatCount == 0) turn(tab - 1)
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> if (down && e.repeatCount == 0) turn(tab + 1)
            else -> return KeyEvent.isGamepadButton(code)
        }
        return true
    }
}

private const val DISCORD = "com.discord"
private const val IISU = "com.iisulauncher"

/** Ways to friends in the apps that know them. iiSU keeps its Discord friends in private storage, so no names appear here. */
fun GuideBuilder.friendRows(a: Activity, invite: String?) {
    fun open(i: Intent?) {
        val o = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
        runCatching { a.startActivity(i!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), o) }
            .onFailure { Toast.makeText(a, "That app could not be opened", Toast.LENGTH_SHORT).show() }
    }
    val pm = a.packageManager
    val discord = pm.getLaunchIntentForPackage(DISCORD); val iisu = pm.getLaunchIntentForPackage(IISU)
    if (discord != null) {
        row(MenuItem("Friends", "Discord", "friends") { open(Intent(Intent.ACTION_VIEW, Uri.parse("https://discord.com/channels/@me")).setPackage(DISCORD)) })
        if (invite != null) row(MenuItem("Invite to play", "Discord", "share") {
            open(Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(DISCORD).putExtra(Intent.EXTRA_TEXT, invite))
        })
    }
    if (iisu != null) row(MenuItem("Party and voice", "iiSU", "gamepad") { open(iisu) })
    note(if (discord == null && iisu == null) "Install Discord or iiSU to reach your friends from here."
        else "iiSU keeps the Discord friends list to itself, so names can't be shown here.")
}

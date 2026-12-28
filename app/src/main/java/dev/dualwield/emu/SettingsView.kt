package dev.dualwield.emu

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

/**
 * The Settings screen, laid over the whole window. With one screen the categories are a [CoverFlow]; with two they are
 * tiles in a glass popup ([TileGrid]). A category grows into a [SettingsPanel]. The panel stays while menus and dialogs
 * are open above it, so the user always comes back to the same place. [covered] runs when nothing below is visible any
 * more, [closing] when the library has to show again, and [closed] when the view can be removed.
 */
@SuppressLint("ViewConstructor")
class SettingsView(
    private val a: Activity, private val cats: List<SettingsCategory>, val popup: Boolean, controller: Boolean,
    private val covered: () -> Unit, private val closing: () -> Unit, private val closed: () -> Unit,
) : FrameLayout(a) {
    private val d = resources.displayMetrics.density
    private val animate get() = ValueAnimator.areAnimatorsEnabled()
    private val home: SettingsHome = if (popup) TileGrid(a, cats, ::open, ::back) else CoverFlow(a, cats, ::moved, ::open)
    private val panel = SettingsPanel(a, ::back)
    private val heading: TextView? = if (popup) null else a.label("Settings", 34f, 800)
    private val exit: RoundGlass? = if (popup) null else RoundGlass(a, "close", "Close settings") { back() }
    private var frost: Frost? = null
    private var opened = -1
    private var progress = 0f       // of the open category
    private var motion: ValueAnimator? = null
    private var live = false
    private var leaving = false
    private var armed = 0
    private val card = RectF()

    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shadeTop = Paint(Paint.DITHER_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val glows = cats.map { c -> RadialGradient(0f, 0f, 1f, intArrayOf(c.color and 0xFFFFFF or 0x70000000, c.color and 0xFFFFFF or 0x2A000000, c.color and 0xFFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP) }

    /** The controller was used last, so show where the focus is. */
    private var ring = controller
        set(v) { field = v; home.ring = v; panel.ring = v }

    init {
        setWillNotDraw(false)
        clipChildren = false; clipToPadding = false
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        accessibilityPaneTitle = "Settings"
        addView(home, LayoutParams(-1, -1))
        heading?.let { it.isAccessibilityHeading = true; addView(it, LayoutParams(-2, -2)) }
        exit?.let { addView(it, LayoutParams(a.dp(48), a.dp(48), Gravity.END)) }
        addView(panel, LayoutParams(-1, -2, Gravity.CENTER))
        panel.visibility = INVISIBLE
        ring = controller
        alpha = 0f
        setOnApplyWindowInsetsListener { _, i -> inset(i); i }
        Frost.take(a) { f -> frost = f; glaze(); appear() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); requestApplyInsets(); requestFocus() }

    @Suppress("DEPRECATION")
    private fun inset(i: WindowInsets) {
        val r = if (Build.VERSION.SDK_INT >= 30) i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).let { Rect(it.left, it.top, it.right, it.bottom) }
            else Rect(i.systemWindowInsetLeft, i.systemWindowInsetTop, i.systemWindowInsetRight, i.systemWindowInsetBottom)
        val side = a.dp(28)
        heading?.layoutParams = LayoutParams(-2, -2).apply { setMargins(side + r.left, a.dp(18) + r.top, 0, 0) }
        exit?.layoutParams = LayoutParams(a.dp(48), a.dp(48), Gravity.END).apply { setMargins(0, a.dp(14) + r.top, a.dp(20) + r.right, 0) }
        home.setPadding(r.left, r.top, r.right, r.bottom)
        (home as? CoverFlow)?.head = r.top + a.dp(66)
        val gap = a.dp(14)
        panel.layoutParams = LayoutParams(-1, -2, Gravity.CENTER).apply { setMargins(gap + r.left, gap + r.top, gap + r.right, gap + r.bottom) }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        glaze()
    }

    private fun glaze() {
        val f = frost ?: return
        if (width == 0 || height == 0) return
        picture.shader = f.shader(false, width, height)
        shadeTop.shader = if (popup) LinearGradient(0f, 0f, 0f, height.toFloat(), 0x99000000.toInt(), 0xCC000000.toInt(), Shader.TileMode.CLAMP)
            else LinearGradient(0f, 0f, 0f, height.toFloat(), intArrayOf(0xFF000000.toInt(), 0xF0000000.toInt(), 0x9E000000.toInt(), 0xFF000000.toInt()), floatArrayOf(0f, 0.12f, 0.36f, 0.68f), Shader.TileMode.CLAMP)
        home.glass(f, width, height)
        exit?.glass(f, width, height)
        panel.glass(f, width, height)
        invalidate()
    }

    /** The library, dark and out of focus, and a glow in the colour of the category in front. */
    override fun onDraw(c: Canvas) {
        c.drawColor(BG)
        if (frost == null) return
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), picture)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shadeTop)
        val reach = maxOf(width, height) * if (popup) 0.4f else 0.45f
        for (i in glows.indices) {
            val near = if (popup) (if (i == opened) progress else 0f) else (home as CoverFlow).front(i)
            if (near <= 0f) continue
            glow.shader = glows[i]
            glow.alpha = (near * if (popup) 130 else 255).toInt()
            val s = c.save()
            c.translate(width / 2f, height * 0.44f)
            c.scale(reach, reach)
            c.drawCircle(0f, 0f, 1f, glow)
            c.restoreToCount(s)
        }
    }

    private fun moved() = invalidate()

    // ------------------------------------------------------------ coming and going

    private fun appear() {
        if (live || leaving) return
        live = true
        Feedback.give(Feedback.Kind.OPEN)
        if (!animate) { alpha = 1f; covered(); return }
        animate().alpha(1f).setDuration(180).withEndAction { if (!leaving) covered() }.start()
        run(0f, 1f, 460, OUT) { home.away(1 - it) }
    }

    /** [now]: without an animation, because something else takes the screen. */
    fun close(now: Boolean = false) {
        if (leaving) return
        leaving = true
        motion?.cancel()
        closing()
        if (now || !animate || !live) { closed(); return }
        Feedback.give(Feedback.Kind.BACK)
        animate().alpha(0f).setDuration(170).withEndAction(closed).start()
        if (opened < 0) run(0f, 0.6f, 170, DecelerateInterpolator()) { home.away(it) }
    }

    private fun run(from: Float, to: Float, time: Long, by: android.animation.TimeInterpolator, end: () -> Unit = {}, step: (Float) -> Unit) {
        motion?.cancel()
        if (!animate) { step(to); end(); return }
        step(from)
        motion = ValueAnimator.ofFloat(from, to).apply {
            duration = time
            interpolator = by
            addUpdateListener { step(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var stopped = false
                override fun onAnimationCancel(x: Animator) { stopped = true }
                override fun onAnimationEnd(x: Animator) { if (!stopped) end() }
            })
            start()
        }
    }

    private fun open(i: Int) {
        if (opened >= 0 || leaving || !live) return
        Feedback.give(Feedback.Kind.OPEN)
        home.choose(i, false)
        home.place(i, card)
        fill(i, home.corner(), CardFace(a, cats[i], card.width().toInt(), card.height().toInt(), !popup))
    }

    /** Shows category [i] in the panel, which grows out of [card]. */
    private fun fill(i: Int, corner: Float, face: CardFace?) {
        val first = opened < 0
        opened = i
        panel.visibility = VISIBLE
        panel.show(cats[i], ::refresh)
        panel.start(card, corner, face)
        home.hide(i)
        exit?.isEnabled = false
        run(0f, 1f, if (first) 430 else 300, OUT) { k ->
            panel.grow(k)
            if (first) reveal(k)
        }
    }

    private fun reveal(k: Float) {
        progress = k.coerceIn(0f, 1f)
        home.away(progress)
        heading?.alpha = 1 - progress
        exit?.alpha = 1 - progress
        invalidate()
    }

    /** One step back: from a category to the cards, from there to the library. */
    fun back() {
        if (leaving) return
        if (opened < 0) { close(); return }
        Feedback.give(Feedback.Kind.BACK)
        val i = opened
        home.place(i, card)
        panel.start(card, home.corner(), CardFace(a, cats[i], card.width().toInt(), card.height().toInt(), !popup))
        val k0 = progress
        opened = -1
        exit?.isEnabled = true
        requestFocus()
        run(k0, 0f, 300, IN, { panel.visibility = INVISIBLE; home.hide(-1) }) { k -> panel.grow(k); reveal(k) }
    }

    /** The category next to the open one, without going back. */
    private fun turn(step: Int) {
        val i = (opened + step + cats.size) % cats.size
        Feedback.give(Feedback.Kind.TAB)
        panel.where(card)
        home.choose(i, false)
        fill(i, panel.corner, null)
        reveal(1f)
    }

    /** Reads all values again, after a change or when a menu above went away. */
    fun refresh() { if (opened >= 0) panel.refresh() }

    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        armed = 0
        if (focus) refresh()
    }

    // ------------------------------------------------------------ input

    /** A tap beside the open category goes back. */
    override fun onInterceptTouchEvent(e: MotionEvent): Boolean =
        opened >= 0 && e.actionMasked == MotionEvent.ACTION_DOWN && (e.x < panel.left || e.x > panel.right || e.y < panel.top || e.y > panel.bottom)

    /** Not a click listener: this view can have the focus, and Android spends the first tap on moving that. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP && live && (popup || opened >= 0)) back()
        return true
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && ring) ring = false
        return super.dispatchTouchEvent(e)
    }

    /** All keys of the window come here first. Returns false for keys that have nothing to do with Settings. */
    fun key(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val code = e.keyCode
        when (code) {
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                // On release, and only for a press that began here.
                if (down) {
                    if (e.repeatCount == 0) armed = code
                    if (code != KeyEvent.KEYCODE_BACK) ring = true
                } else if (armed == code) {
                    armed = 0
                    if (!e.isCanceled) when (code) {
                        KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> back()
                        else -> if (opened >= 0) panel.press() else open(home.index)
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_BUTTON_START -> { if (down && e.repeatCount == 0) close(); return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (!down) return true
                armed = 0
                ring = true
                if (!live || leaving) return true
                if (opened < 0) home.move(code, e.repeatCount > 0)
                else when (code) {
                    KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> if (e.repeatCount == 0) turn(-1)
                    KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> if (e.repeatCount == 0) turn(1)
                    KeyEvent.KEYCODE_DPAD_UP -> panel.step(-1, e.repeatCount > 0)
                    KeyEvent.KEYCODE_DPAD_DOWN -> panel.step(1, e.repeatCount > 0)
                }
                return true
            }
        }
        return KeyEvent.isGamepadButton(code)
    }

    override fun onDetachedFromWindow() { motion?.cancel(); super.onDetachedFromWindow() }

    private companion object {
        val OUT = PathInterpolator(0.16f, 1.05f, 0.24f, 1f)
        val IN = PathInterpolator(0.3f, 0f, 0.1f, 1f)
    }
}

// ---------------------------------------------------------------- pieces

/** Round button of the same glass as the cards. */
@SuppressLint("ViewConstructor")
internal class RoundGlass(c: Context, icon: String, name: String, onClick: () -> Unit) : View(c) {
    private val d = resources.displayMetrics.density
    private val glass = FrostedGlass(c, 0xFFB9BDC9.toInt(), 0.12f, 0.3f)
    private val symbol = IconDrawable(icon, INK)
    private val box = RectF()
    private val spot = IntArray(2)
    private val press = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }

    init {
        contentDescription = name
        defaultFocusHighlightEnabled = false
        setOnClickListener { onClick() }
        isFocusable = false   // B does the same
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
    fun glass(f: Frost, w: Int, h: Int) { glass.set(f, w, h); invalidate() }
    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        // The glass is a little smaller than the area that takes the touch.
        box.set(2 * d, 2 * d, w - 2 * d, h - 2 * d)
        val m = w * 30 / 100
        symbol.setBounds(m, m, w - m, h - m)
    }

    override fun onDraw(c: Canvas) {
        getLocationInWindow(spot)
        glass.draw(c, box, 99 * d, spot[0].toFloat(), spot[1].toFloat())
        if (isPressed) c.drawOval(box, press)
        symbol.draw(c)
    }
}

/** On and off as a drop of glass that slides and stretches. */
internal class GlassSwitch(c: Context) : View(c) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * d }
    private val drop = Paint(Paint.ANTI_ALIAS_FLAG)
    private var k = 0f
    private var on = false
    private var slide: ValueAnimator? = null

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun set(to: Boolean, smooth: Boolean) {
        if (to == on && slide?.isRunning == true) return
        on = to
        slide?.cancel()
        val end = if (to) 1f else 0f
        if (!smooth || k == end || !ValueAnimator.areAnimatorsEnabled()) { k = end; invalidate(); return }
        slide = ValueAnimator.ofFloat(k, end).apply {
            duration = 300
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { k = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((56 * d).toInt(), (34 * d).toInt())

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        edge.shader = LinearGradient(0f, 0f, w * 0.3f, h.toFloat(), 0x33FFFFFF, 0x8CFFFFFF.toInt(), Shader.TileMode.CLAMP)
        drop.shader = LinearGradient(0f, 4 * d, 0f, h - 4 * d, -1, 0xFFDADCE4.toInt(), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val t = k.coerceIn(0f, 1f)
        paint.color = mix(0xFF3A3B42.toInt(), ACCENT, t)
        c.drawRoundRect(0.6f * d, 0.6f * d, w - 0.6f * d, h - 0.6f * d, h / 2, h / 2, paint)
        c.drawRoundRect(0.6f * d, 0.6f * d, w - 0.6f * d, h - 0.6f * d, h / 2, h / 2, edge)
        val r = h / 2 - 3.5f * d
        val x = h / 2 + (w - h) * k
        val wide = r + 5 * d * (1 - abs(2 * t - 1))
        paint.color = 0x40000000
        c.drawRoundRect(x - wide - d, h / 2 - r + d, x + wide + d, h / 2 + r + 2 * d, r, r, paint)
        c.drawRoundRect(x - wide, h / 2 - r, x + wide, h / 2 + r, r, r, drop)
    }
}

/** One setting: symbol, name with a note, and its value, a switch or an arrow. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class SettingRow(c: Context, val item: SettingsItem, color: Int, private val showRing: () -> Boolean, private val changed: () -> Unit) : LinearLayout(c) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val box = RectF()
    private val state = c.label("", 14f, 500, 0xE0FFFFFF.toInt(), 2)
    private val switch = if (item.on != null) GlassSwitch(c) else null
    private var ready = false

    init {
        setWillNotDraw(false)
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = c.dp(66)
        setPadding(c.dp(14), c.dp(11), c.dp(16), c.dp(11))
        addView(ImageView(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(mix(color, -1, 0.12f), mix(color, 0xFF000000.toInt(), 0.4f))).apply {
                cornerRadius = 13 * d; setStroke(c.dp(1), 0x40FFFFFF)
            }
            val p = c.dp(10)
            setPadding(p, p, p, p)
            setImageDrawable(IconDrawable(item.icon, INK))
        }, LayoutParams(c.dp(42), c.dp(42)))
        addView(LinearLayout(c).apply {
            orientation = VERTICAL
            addView(c.label(item.label, 16f, 600, lines = 2))
            if (item.note != null) addView(c.label(item.note, 13f, 400, INK_MUTED, 8).apply { setLineSpacing(0f, 1.15f) }, LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
            if (switch != null) addView(state, LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
        }, LayoutParams(0, -2, 1f).apply { marginStart = c.dp(14); marginEnd = c.dp(12) })
        if (switch != null) addView(switch) else {
            state.gravity = Gravity.END
            state.maxWidth = min(c.dp(230), resources.displayMetrics.widthPixels * 34 / 100)
            addView(state)
            if (item.action != null) addView(ImageView(c).apply { setImageDrawable(IconDrawable("next", 0x99FFFFFF.toInt())) }, LayoutParams(c.dp(18), c.dp(18)).apply { marginStart = c.dp(6) })
        }
        defaultFocusHighlightEnabled = false
        isFocusable = true
        if (item.action != null) {
            isFocusableInTouchMode = true
            setOnClickListener {
                Feedback.give(Feedback.Kind.TAP)
                item.action.invoke()
                changed()
            }
            // Take the focus before the click is decided; Android would spend the first tap on it.
            setOnTouchListener { v, e -> if (e.actionMasked == MotionEvent.ACTION_UP && !v.isFocused) v.requestFocus(); false }
        }
        read()
        ready = true
    }

    fun read() {
        val v = item.value()
        state.text = v ?: ""
        state.visibility = if (v == null) GONE else VISIBLE
        item.on?.invoke()?.let { on ->
            switch!!.set(on, ready)
            if (Build.VERSION.SDK_INT >= 30) stateDescription = if (on) "On" else "Off"
        }
    }

    override fun onInitializeAccessibilityNodeInfo(i: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(i)
        if (item.on != null) { i.className = "android.widget.Switch"; i.isCheckable = true; i.isChecked = item.on.invoke() }
        else if (item.action != null) i.className = "android.widget.Button"
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    override fun onDraw(c: Canvas) {
        val m = 1.5f * d
        box.set(m, m, width - m, height - m)
        val focus = isFocused && showRing()
        paint.color = if (isPressed) 0x3DFFFFFF else if (focus) 0x2EFFFFFF else 0x14FFFFFF
        c.drawRoundRect(box, 22 * d, 22 * d, paint)
        line.strokeWidth = if (focus) 2.5f * d else d
        line.color = if (focus) -1 else 0x1AFFFFFF
        c.drawRoundRect(box, 22 * d, 22 * d, line)
    }
}

/** The open category. Its glass grows out of the card that was chosen, and shrinks back into it. */
@SuppressLint("ViewConstructor")
internal class SettingsPanel(c: Context, onBack: () -> Unit) : FrameLayout(c) {
    private val d = resources.displayMetrics.density
    private val back = RoundGlass(c, "back", "Back to all settings", onBack)
    private val title = c.label("", 26f, 750).apply { isAccessibilityHeading = true }
    private val note = c.label("", 14f, 400, INK_MUTED, 2)
    private val hint = c.label("L1   R1", 12f, 700, INK_MUTED).apply {
        background = GradientDrawable().apply { cornerRadius = 99 * d; setColor(0x1FFFFFFF); setStroke(c.dp(1), 0x33FFFFFF) }
        setPadding(c.dp(12), c.dp(7), c.dp(12), c.dp(7))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(c.dp(12), c.dp(4), c.dp(12), c.dp(14)) }
    private val scroll = ScrollView(c).apply {
        isFocusable = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(c.dp(20))
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        addView(list, LayoutParams(-1, -2))
    }
    private val column = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(c.dp(14), c.dp(14), c.dp(20), c.dp(12))
            addView(back, LinearLayout.LayoutParams(c.dp(48), c.dp(48)))
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                addView(note, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = c.dp(12) })
            addView(hint, LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(8) })
        })
        addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))
    }

    private var frost: Frost? = null
    private var frostW = 0
    private var frostH = 0
    private val glasses = HashMap<Int, FrostedGlass>()
    private var glass: FrostedGlass? = null
    private var rows = listOf<SettingRow>()
    private var face: CardFace? = null
    private val from = RectF()      // in the window
    private val now = RectF()
    private var fromCorner = 0f
    private var k = 1f
    val corner = 34 * d

    var ring = false
        set(v) { field = v; hint.visibility = if (v) VISIBLE else GONE; for (r in rows) r.invalidate() }

    init {
        setWillNotDraw(false)
        clipChildren = false
        isClickable = true
        addView(column, LayoutParams(-1, -2))
    }

    fun glass(f: Frost, w: Int, h: Int) {
        frost = f; frostW = w; frostH = h
        for (g in glasses.values) g.set(f, w, h)
        back.glass(f, w, h)
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        val most = (680 * d).toInt()
        super.onMeasure(if (MeasureSpec.getSize(w) > most) MeasureSpec.makeMeasureSpec(most, MeasureSpec.EXACTLY) else w, h)
    }

    fun show(cat: SettingsCategory, changed: () -> Unit) {
        title.text = cat.title
        note.text = cat.note
        glass = glasses.getOrPut(cat.color) { FrostedGlass(context, cat.color, 0.16f, 0.30f).also { g -> frost?.let { g.set(it, frostW, frostH) } } }
        list.removeAllViews()
        rows = cat.items.map { SettingRow(context, it, cat.color, { ring }, changed) }
        rows.forEachIndexed { i, r -> list.addView(r, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = context.dp(6) }) }
        scroll.scrollTo(0, 0)
        rows.firstOrNull { it.item.action != null }?.requestFocus()
    }

    fun refresh() { for (r in rows) r.read() }

    /** The next row that does something. A new press wraps around, holding the button stops at the end. */
    fun step(by: Int, repeat: Boolean) {
        val able = rows.filter { it.item.action != null }
        if (able.isEmpty()) return
        val at = able.indexOfFirst { it.isFocused }
        val to = if (at < 0) 0 else if (at + by in able.indices) at + by else if (repeat) at else (at + by + able.size) % able.size
        if (to != at) Feedback.give(Feedback.Kind.MOVE)
        able[to].requestFocus()
        // Show what stands above and below the rows that take the focus as well.
        if (to == 0) scroll.smoothScrollTo(0, 0) else if (to == able.size - 1) scroll.smoothScrollTo(0, list.height)
    }

    fun press() { rows.firstOrNull { it.isFocused }?.performClick() }

    /** Where the panel is in the window. */
    fun where(out: RectF) = out.set(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())

    fun start(place: RectF, corner: Float, f: CardFace?) { from.set(place); fromCorner = corner; face = f }

    fun grow(to: Float) {
        k = to
        column.alpha = ((to - 0.25f) / 0.6f).coerceIn(0f, 1f)
        column.translationY = (1 - to) * 26 * d
        invalidate()
    }

    private fun lens() {
        now.set((from.left - left) * (1 - k), (from.top - top) * (1 - k), width * k + (from.right - left) * (1 - k), height * k + (from.bottom - top) * (1 - k))
    }

    override fun onDraw(c: Canvas) {
        lens()
        val r = fromCorner + (corner - fromCorner) * k
        glass?.draw(c, now, r, left.toFloat(), top.toFloat())
        // What was on the card fades out while the settings fade in.
        val f = face
        if (f != null && k < 0.5f) {
            val s = c.saveLayerAlpha(now, ((1 - k * 2) * 255).toInt().coerceIn(0, 255))
            c.translate(now.centerX() - from.width() / 2, now.centerY() - from.height() / 2)
            f.draw(c)
            c.restoreToCount(s)
        }
    }

    override fun dispatchDraw(c: Canvas) {
        if (k >= 0.999f) { super.dispatchDraw(c); return }
        val s = c.save()
        c.clipRect(now)
        super.dispatchDraw(c)
        c.restoreToCount(s)
    }
}

/** The popup for devices with two screens: one pane of glass with a large tile for each category. */
@SuppressLint("ViewConstructor")
internal class TileGrid(c: Context, private val cats: List<SettingsCategory>, private val open: (Int) -> Unit, onClose: () -> Unit) : SettingsHome(c) {
    private val d = resources.displayMetrics.density
    private val tiles = cats.mapIndexed { i, cat -> GlassCard(c, this, i, cat, false).apply { setOnClickListener { index = i; open(i) } } }
    private val title = c.label("Settings", 26f, 750).apply { isAccessibilityHeading = true }
    private val exit = RoundGlass(c, "close", "Close settings", onClose)
    private val glass = FrostedGlass(c, 0xFF8E96AB.toInt(), 0.10f, 0.26f)
    private val pane = RectF()
    private val inside = object : ViewGroup(c) {
        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), rowsHigh() + (28 * d).toInt())
        override fun onLayout(x: Boolean, l: Int, t: Int, r: Int, b: Int) {
            for (i in tiles.indices) {
                val row = i / columns
                val inRow = min(columns, tiles.size - row * columns)
                val start = (width - inRow * tileW - (inRow - 1) * gap) / 2
                val x0 = start + (i % columns) * (tileW + gap)
                val y0 = (8 * d).toInt() + row * (tileH + gap)
                tiles[i].layout(x0, y0, x0 + tileW, y0 + tileH)
            }
            settle()
        }
    }
    private val scroll = ScrollView(c).apply {
        isFocusable = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(c.dp(18))
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        clipChildren = false
        inside.clipChildren = false
        addView(inside, FrameLayout.LayoutParams(-1, -2))
        setOnScrollChangeListener { _, _, _, _, _ -> settle() }
    }
    private val gap = c.dp(12)
    private var columns = 1
    private var tileW = 0
    private var tileH = 0
    private var gone = 0f

    init {
        setWillNotDraw(false)
        clipChildren = false; clipToPadding = false
        for (t in tiles) inside.addView(t)
        addView(title); addView(exit); addView(scroll)
        // A tap beside the glass closes the popup; one on the glass does nothing.
        setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN && !pane.contains(e.x, e.y)) false else pane.contains(e.x, e.y) }
    }

    private fun rowsHigh(): Int { val rows = ceil(tiles.size / columns.toFloat()).toInt(); return rows * tileH + (rows - 1) * gap }

    override fun repaint() { for (t in tiles) t.invalidate() }

    override fun glass(f: Frost, width: Int, height: Int) {
        glass.set(f, width, height)
        exit.glass(f, width, height)
        for (t in tiles) t.glass(f, width, height)
        invalidate()
    }

    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
        setMeasuredDimension(w, h)
        val edge = (18 * d).toInt()
        val roomW = min(w - paddingLeft - paddingRight - 2 * edge, (720 * d).toInt())
        val roomH = h - paddingTop - paddingBottom - 2 * edge
        val innerW = roomW - 2 * side
        columns = ((innerW + gap) / (118 * d + gap)).toInt().coerceIn(2, 5)
        // Narrower tiles rather than a third row that has to be scrolled to.
        if (columns == 5 && tiles.size > 10 && innerW >= 6 * 98 * d + 5 * gap) columns = 6
        // Rather 5 and 4 than 4, 4 and 1.
        while (columns > 3 && tiles.size % columns == 1) columns--
        tileW = (innerW - (columns - 1) * gap) / columns
        val rows = ceil(tiles.size / columns.toFloat()).toInt()
        val fit = (roomH - header - 28 * d - (rows - 1) * gap) / rows
        tileH = fit.coerceIn(112 * d, min(tileW * 1.12f, 150 * d)).toInt()
        val high = min(roomH, header + rowsHigh() + (28 * d).toInt())
        val x = (w - roomW) / 2f; val y = paddingTop + edge + (roomH - high) / 2f
        pane.set(x, y, x + roomW, y + high)
        val exact = MeasureSpec.EXACTLY
        for (t in tiles) t.measure(MeasureSpec.makeMeasureSpec(tileW, exact), MeasureSpec.makeMeasureSpec(tileH, exact))
        title.measure(MeasureSpec.makeMeasureSpec(roomW, MeasureSpec.AT_MOST), 0)
        exit.measure(MeasureSpec.makeMeasureSpec((48 * d).toInt(), exact), MeasureSpec.makeMeasureSpec((48 * d).toInt(), exact))
        scroll.measure(MeasureSpec.makeMeasureSpec(innerW + 2 * bleed, exact), MeasureSpec.makeMeasureSpec(high - header, exact))
        // The glow around the tiles may reach over the edge, but not tiles that are scrolled away.
        scroll.clipBounds = if (header + rowsHigh() + 28 * d > roomH + 1) android.graphics.Rect(0, 0, scroll.measuredWidth, scroll.measuredHeight) else null
    }

    private val side = c.dp(22)
    private val header = c.dp(68)
    private val bleed = c.dp(8)     // room for the focus ring

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val x = pane.left.toInt(); val y = pane.top.toInt()
        title.layout(x + side + (4 * d).toInt(), y + (header - title.measuredHeight) / 2 + (3 * d).toInt(), x + side + (4 * d).toInt() + title.measuredWidth, y + (header + title.measuredHeight) / 2 + (3 * d).toInt())
        exit.layout(pane.right.toInt() - (14 + 48).let { (it * d).toInt() }, y + (12 * d).toInt(), pane.right.toInt() - (14 * d).toInt(), y + (60 * d).toInt())
        scroll.layout(x + side - bleed, y + header, x + side - bleed + scroll.measuredWidth, y + header + scroll.measuredHeight)
        settle()
    }

    /** Tells each tile where it is, so it bends the right part of the picture. */
    private fun settle() {
        for (t in tiles) {
            t.windowX = (scroll.left + t.left).toFloat()
            t.windowY = (scroll.top + t.top - scroll.scrollY).toFloat()
            t.invalidate()
        }
    }

    override fun onDraw(c: Canvas) { glass.draw(c, pane, 36 * d, 0f, 0f) }

    override fun choose(i: Int, smooth: Boolean) {
        index = i
        repaint()
        val t = tiles[i]
        if (t.top < scroll.scrollY || t.bottom > scroll.scrollY + scroll.height) {
            val y = t.top - (scroll.height - t.height) / 2
            if (smooth) scroll.smoothScrollTo(0, y) else scroll.scrollTo(0, y)
        }
    }

    override fun move(code: Int, repeat: Boolean): Boolean {
        val last = tiles.size - 1
        val row = index / columns
        val to = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> index - 1
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> index + 1
            KeyEvent.KEYCODE_DPAD_UP -> if (row > 0) index - columns else index
            KeyEvent.KEYCODE_DPAD_DOWN -> if (row < last / columns) min(last, index + columns) else index
            else -> index
        }
        if (to == index || to !in 0..last) return false
        Feedback.give(Feedback.Kind.MOVE)
        choose(to, true)
        return true
    }

    override fun place(i: Int, out: RectF) {
        val t = tiles[i]
        val x = (scroll.left + t.left).toFloat(); val y = (scroll.top + t.top - scroll.scrollY).toFloat()
        out.set(x, y, x + t.width, y + t.height)
    }

    override fun corner() = tiles[0].corner

    override fun away(k: Float) {
        gone = k
        alpha = 1 - k
        val s = 1 - 0.07f * k
        scaleX = s; scaleY = s
    }

    override fun hide(i: Int) {}
}

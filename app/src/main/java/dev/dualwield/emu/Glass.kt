package dev.dualwield.emu

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * One row of a [glassMenu]. [value] is the current setting, shown on the right.
 * [icon] is a name known to [IconDrawable]; null or an unknown name shows no icon.
 */
class MenuItem(val label: String, val value: String? = null, val icon: String? = null, val action: () -> Unit)

/** The frosted panel behind [glassMenu]. INK and INK_MUTED are readable on it over any picture. */
fun Context.glassPanel(): Drawable = GlassDrawable(resources.displayMetrics.density, GlassDrawable.Kind.PANEL)

// ---------------------------------------------------------------- dialogs

/**
 * Shows a scrolling glass menu. Choosing an item closes the menu, runs [onDismiss], then the item's action.
 * If the activity is already finishing nothing is shown and no callback runs.
 */
fun Activity.glassMenu(
    title: String, items: List<MenuItem>, subtitle: String? = null, selected: Int = 0, onDismiss: () -> Unit = {},
): Dialog {
    val dialog = GlassDialog(this, 480, onDismiss)
    dialog.header(title, subtitle)
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(4), dp(10), dp(12))
    }
    val density = resources.displayMetrics.density
    val icons = items.map { item -> item.icon?.takeIf { it in IconDrawable.NAMES }?.let { IconDrawable(it, ACCENT) } }
    val iconColumn = icons.any { it != null }
    val rows = items.mapIndexed { i, item ->
        LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            setPadding(dp(14), dp(7), dp(16), dp(7))
            background = GlassDrawable(density, GlassDrawable.Kind.ROW)
            if (iconColumn) addView(ImageView(context).apply { setImageDrawable(icons[i]) },
                LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
            addView(label(item.label, 16f, 500, lines = 2), LinearLayout.LayoutParams(0, -2, 1f))
            if (item.value != null) addView(label(item.value, 14f, 400, INK_MUTED, 2).apply { gravity = Gravity.END; maxWidth = dp(200) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
            setOnClickListener { Feedback.give(Feedback.Kind.TAP); dialog.close(item.action) }
            keepFocusInTouchMode()
        }.also { column.addView(it, LinearLayout.LayoutParams(-1, -2)) }
    }
    val scroll = dialog.scroller(column)
    val start = selected.coerceIn(0, maxOf(0, rows.size - 1))
    dialog.keys = { code, repeat ->
        val at = rows.indexOfFirst { it.isFocused }.let { if (it < 0) start else it }
        val last = rows.size - 1
        val to = when (code) {
            // A new press wraps around; holding the button stops at the end.
            KeyEvent.KEYCODE_DPAD_UP -> if (at > 0) at - 1 else if (repeat) 0 else last
            KeyEvent.KEYCODE_DPAD_DOWN -> if (at < last) at + 1 else if (repeat) last else 0
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> maxOf(0, at - 5)
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> min(last, at + 5)
            else -> -2
        }
        if (to != -2) {
            if (to != at) Feedback.give(Feedback.Kind.MOVE)
            rows.getOrNull(to)?.requestFocus()
        }
        to != -2
    }
    dialog.open(rows.getOrNull(start)) {
        // Put the current choice in the middle, so its neighbours are visible too.
        rows.getOrNull(start)?.let { scroll.scrollTo(0, it.top + it.height / 2 - scroll.height / 2) }
    }
    return dialog
}

/** [onCancel] runs for the negative button, Back, gamepad B or a tap outside. */
fun Activity.glassMessage(
    title: String, text: String, positive: String = "OK", negative: String? = null,
    onCancel: () -> Unit = {}, onPositive: () -> Unit = {},
): Dialog {
    val dialog = GlassDialog(this, 520) {}
    dialog.cancelled = onCancel
    dialog.header(title, null)
    val scroll = dialog.scroller(label(text, 15f, 400, lines = Int.MAX_VALUE).apply {
        setLineSpacing(0f, 1.25f)
        setPadding(dp(24), dp(4), dp(24), dp(12))
    })
    val ok = pill(positive) { dialog.close(onPositive) }.apply { isSelected = true }
    val buttons = LinearLayout(this).apply {
        gravity = Gravity.END
        setPadding(dp(20), dp(8), dp(20), dp(18))
        fun add(v: TextView) {
            v.minWidth = dp(112)
            v.keepFocusInTouchMode()
            addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        }
        if (negative != null) add(pill(negative) { dialog.cancel() })
        add(ok)
    }
    dialog.panel.addView(buttons, LinearLayout.LayoutParams(-1, -2))
    dialog.keys = { code, _ ->
        val by = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> -dp(48)
            KeyEvent.KEYCODE_DPAD_DOWN -> dp(48)
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> -scroll.height * 3 / 4
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> scroll.height * 3 / 4
            else -> null
        }
        if (by != null) scroll.scrollBy(0, by)
        by != null
    }
    dialog.open(ok) {}
    return dialog
}

/**
 * Lets a view show focus even when the last input was a touch, for example the Menu button on the bottom
 * screen. Android would spend the first tap on moving the focus, so move it just before the click is decided.
 */
@SuppressLint("ClickableViewAccessibility")
internal fun View.keepFocusInTouchMode() {
    isFocusable = true
    isFocusableInTouchMode = true
    defaultFocusHighlightEnabled = false
    setOnTouchListener { v, e -> if (e.actionMasked == MotionEvent.ACTION_UP && !v.isFocused) v.requestFocus(); false }
}

/** Full-screen transparent window with a centred glass panel. */
internal class GlassDialog(private val host: Activity, maxWidthDp: Int, private val onClosed: () -> Unit) :
    Dialog(host, R.style.DualWield_Glass) {

    val panel = GlassPanel(host, host.dp(maxWidthDp))
    /** Handles navigation keys: (key code, is a repeat) -> handled. */
    var keys: (Int, Boolean) -> Boolean = { _, _ -> false }
    var cancelled: () -> Unit = {}
    /** For a dialog with a text field: what Enter does. The panel then also stays clear of the keyboard. */
    var enter: (() -> Unit)? = null
    private val root = FrameLayout(host)
    private var fallback: View? = null
    private var live = false
    private var armed = 0

    fun header(title: String, subtitle: String?) {
        panel.addView(host.label(title, 24f, 700, lines = 2).apply {
            setPadding(host.dp(24), host.dp(22), host.dp(24), host.dp(if (subtitle == null) 12 else 0))
        })
        if (subtitle != null) panel.addView(host.label(subtitle, 14f, 400, INK_MUTED, 3).apply {
            setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(12))
        })
    }

    fun scroller(content: View) = ScrollView(host).apply {
        isFocusable = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(host.dp(24))
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(content, FrameLayout.LayoutParams(-1, -2))
        // Wraps short content, and shrinks when the panel reaches the screen height.
        panel.addView(this, LinearLayout.LayoutParams(-1, -2, 1f))
    }

    fun open(focus: View?, onLayout: () -> Unit) {
        if (host.isFinishing || host.isDestroyed) return
        fallback = focus
        val gap = host.dp(12)
        root.setPadding(gap, gap, gap, gap)
        root.addView(panel, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        root.setOnClickListener { cancel() }
        root.isFocusable = false
        panel.isClickable = true
        panel.isFocusable = false
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = if (enter != null) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
                v.setPadding(gap + i.left, gap + i.top, gap + i.right, gap + maxOf(i.bottom, keyboard))
            } else @Suppress("DEPRECATION") v.setPadding(gap + insets.systemWindowInsetLeft, gap + insets.systemWindowInsetTop,
                gap + insets.systemWindowInsetRight, gap + insets.systemWindowInsetBottom)
            insets
        }
        setContentView(root, ViewGroup.LayoutParams(-1, -1))

        val w = window!!
        var blurred = false
        w.setLayout(-1, -1)
        w.attributes = w.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= 31 && host.windowManager.isCrossWindowBlurEnabled) {
                flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                blurBehindRadius = host.dp(26)
                blurred = true
                panel.background.level = 1
            }
        }
        root.setBackgroundColor(if (blurred) 0x40000000 else 0x80000000.toInt())
        matchBars()
        // Not focusable while it is added, otherwise the system bars can flash over an immersive game.
        w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        live = true
        try { show() } catch (e: WindowManager.BadTokenException) { live = false; return }
        Feedback.opened()
        w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        focus?.requestFocus()

        val animate = ValueAnimator.areAnimatorsEnabled()
        if (animate) { panel.alpha = 0f; panel.scaleX = 0.94f; panel.scaleY = 0.94f }
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                onLayout()
                if (animate) panel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160)
                    .setInterpolator(DecelerateInterpolator(1.6f)).withLayer().start()
                return true
            }
        })
    }

    /** Copies the bar visibility of the activity below, so opening a dialog changes nothing on screen. */
    @Suppress("DEPRECATION")
    private fun matchBars() {
        val w = window!!
        val below = host.window.decorView
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false)
            if (below.rootWindowInsets?.isVisible(WindowInsets.Type.statusBars()) != true) w.insetsController?.apply {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsets.Type.systemBars())
            }
        } else {
            w.decorView.systemUiVisibility = below.systemUiVisibility or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    /** Closes the dialog, then runs [after]. A second tap during the same frame does nothing. */
    fun close(after: () -> Unit) {
        if (!live) return
        dismiss()
        after()
    }

    override fun cancel() {
        if (!live) return
        Feedback.give(Feedback.Kind.BACK)
        super.cancel()
        cancelled()
    }

    // Dialog's own dismiss listener is posted, which would run it after the item's action.
    override fun dismiss() {
        if (Looper.myLooper() != Looper.getMainLooper()) { Handler(Looper.getMainLooper()).post { dismiss() }; return }
        if (!live) return
        live = false
        Feedback.closed()
        super.dismiss()
        onClosed()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        val down = e.action == KeyEvent.ACTION_DOWN
        when (code) {
            // Otherwise Android goes to its home screen.
            KeyEvent.KEYCODE_BUTTON_MODE -> return HoldButton.key(host, e) { cancel() }
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_B -> {
                val go = enter
                if (go != null && (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) && target() is android.widget.EditText) {
                    if (down && e.repeatCount == 0) go()
                    return true
                }
                // Act on release, and only for a press that began here: the game must not see half of it.
                if (down) {
                    if (e.repeatCount == 0) { armed = code; if (code != KeyEvent.KEYCODE_BUTTON_B) target()?.isPressed = true }
                } else if (armed == code) {
                    armed = 0
                    val v = target()
                    v?.isPressed = false
                    if (!e.isCanceled) { if (code == KeyEvent.KEYCODE_BUTTON_B) cancel() else v?.performClick() }
                }
                return true
            }
        }
        if (down) {
            // Moving away while A is held must not activate another row, or leave this one looking pressed.
            if (armed != 0) { armed = 0; target()?.isPressed = false }
            if (keys(code, e.repeatCount > 0)) return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun target(): View? = panel.findFocus() ?: fallback
}

internal class GlassPanel(c: Context, private val maxWidth: Int) : LinearLayout(c) {
    init {
        orientation = VERTICAL
        background = c.glassPanel()
    }

    override fun onMeasure(w: Int, h: Int) =
        super.onMeasure(MeasureSpec.makeMeasureSpec(min(MeasureSpec.getSize(w), maxWidth), MeasureSpec.EXACTLY), h)
}

// ---------------------------------------------------------------- drawables

/** Smoked glass for menus and capsules: a tint, a light rim, and a white fill for the main action. */
internal class GlassDrawable(private val density: Float, private val kind: Kind) : Drawable() {
    enum class Kind { PILL, ROW, PANEL }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * density }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * density }
    private val body = RectF()
    private val line = RectF()
    private var radius = 0f
    private var focused = false
    private var pressed = false
    private var selected = false

    override fun isStateful() = kind != Kind.PANEL

    override fun onStateChange(state: IntArray): Boolean {
        focused = android.R.attr.state_focused in state
        pressed = android.R.attr.state_pressed in state
        selected = android.R.attr.state_selected in state
        invalidateSelf()
        return true
    }

    /** Level 1: the picture behind the panel is blurred, so the panel can be clearer. */
    override fun onLevelChange(level: Int): Boolean { invalidateSelf(); return true }

    override fun onBoundsChange(b: Rect) {
        val m = if (kind == Kind.PANEL) 0f else 2 * density
        body.set(b.left + m, b.top + m, b.right - m, b.bottom - m)
        radius = min(when (kind) { Kind.PILL -> 99f; Kind.PANEL -> 32f; Kind.ROW -> 18f } * density, body.height() / 2)
        rim.shader = LinearGradient(body.left, body.top, body.left + body.width() * 0.4f, body.bottom,
            intArrayOf(0x8CFFFFFF.toInt(), 0x1FFFFFFF, 0x47FFFFFF), null, Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas) {
        fill.color = when (kind) {
            Kind.PANEL -> if (level == 1) 0xB81C1C1E.toInt() else 0xF51C1C1E.toInt()
            Kind.ROW -> if (pressed) 0x47FFFFFF else if (focused) 0x2EFFFFFF else 0
            Kind.PILL -> if (selected) (if (pressed) 0xFFD5D5DA.toInt() else -1) else if (pressed) 0x59FFFFFF else 0x2EFFFFFF
        }
        c.drawRoundRect(body, radius, radius, fill)
        if (kind == Kind.PILL && focused) {
            ring.color = if (selected) ACCENT else -1
            outline(c, ring)
        } else if (kind != Kind.ROW || focused) outline(c, rim)
    }

    private fun outline(c: Canvas, p: Paint) {
        val w = p.strokeWidth / 2
        line.set(body); line.inset(w, w)
        c.drawRoundRect(line, radius - w, radius - w, p)
    }

    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** A line symbol in one colour, drawn from paths on a 24 by 24 grid. */
internal class IconDrawable(private val name: String, color: Int) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = Paint.Style.STROKE; strokeWidth = 2f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val lines = Path()
    private val shapes = Path()

    init { shape() }

    override fun draw(c: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val s = c.save()
        val k = min(b.width(), b.height()) / 24f
        c.translate(b.exactCenterX() - 12 * k, b.exactCenterY() - 12 * k)
        c.scale(k, k)
        c.drawPath(lines, stroke)
        c.drawPath(shapes, solid)
        c.restoreToCount(s)
    }

    /** Adds an open line through the given x, y pairs. */
    private fun line(vararg p: Float) {
        lines.moveTo(p[0], p[1])
        for (i in 2 until p.size step 2) lines.lineTo(p[i], p[i + 1])
    }

    private fun triangle(x: Float, w: Float) {
        shapes.moveTo(x, 5f); shapes.lineTo(x + w, 12f); shapes.lineTo(x, 19f); shapes.close()
    }

    private fun box(l: Float, t: Float, r: Float, b: Float, round: Float) = lines.addRoundRect(l, t, r, b, round, round, Path.Direction.CW)
    private fun ring(x: Float, y: Float, r: Float) = lines.addCircle(x, y, r, Path.Direction.CW)
    private fun dot(x: Float, y: Float, r: Float) = shapes.addCircle(x, y, r, Path.Direction.CW)

    private fun speaker() { line(3f, 9.5f, 6.5f, 9.5f, 11f, 5.5f, 11f, 18.5f, 6.5f, 14.5f, 3f, 14.5f); lines.close() }
    private fun micStand() { lines.addArc(5.5f, 4.5f, 18.5f, 17.5f, 0f, 180f); line(12f, 17.5f, 12f, 21f); line(8.5f, 21f, 15.5f, 21f) }

    private fun shape() {
        when (name) {
            "play" -> triangle(7.5f, 12f)
            "fast" -> { triangle(3.5f, 8.5f); triangle(12f, 8.5f) }
            "save" -> { line(12f, 4f, 12f, 14f); line(8f, 10f, 12f, 14f, 16f, 10f); line(4f, 15f, 4f, 20f, 20f, 20f, 20f, 15f) }
            "load" -> { line(12f, 14f, 12f, 4f); line(8f, 8f, 12f, 4f, 16f, 8f); line(4f, 15f, 4f, 20f, 20f, 20f, 20f, 15f) }
            "slot" -> { box(4f, 9f, 15f, 20f, 2f); line(9f, 4f, 20f, 4f, 20f, 15f) }
            "swap" -> {
                line(8f, 20f, 8f, 4f); line(4.5f, 7.5f, 8f, 4f, 11.5f, 7.5f)
                line(16f, 4f, 16f, 20f); line(12.5f, 16.5f, 16f, 20f, 19.5f, 16.5f)
            }
            "picture" -> {
                box(3f, 5f, 21f, 19f, 2f); line(3.5f, 17f, 9f, 11f, 13f, 15f, 15.5f, 13f, 20.5f, 17.5f); dot(15.5f, 9f, 1.6f)
            }
            "wide" -> { box(2f, 6f, 22f, 18f, 2f); line(8.5f, 9.5f, 6f, 12f, 8.5f, 14.5f); line(15.5f, 9.5f, 18f, 12f, 15.5f, 14.5f) }
            "scale" -> {
                line(14f, 4f, 20f, 4f, 20f, 10f); line(20f, 4f, 13.5f, 10.5f)
                line(10f, 20f, 4f, 20f, 4f, 14f); line(4f, 20f, 10.5f, 13.5f)
            }
            "gear" -> {
                ring(12f, 12f, 6f); ring(12f, 12f, 2f)
                for (i in 0 until 8) {
                    val a = Math.PI * i / 4
                    val x = cos(a).toFloat(); val y = sin(a).toFloat()
                    line(12 + 6.5f * x, 12 + 6.5f * y, 12 + 9.2f * x, 12 + 9.2f * y)
                }
            }
            "restart" -> {
                lines.addArc(4.5f, 4.5f, 19.5f, 19.5f, 20f, 290f)
                lines.lineTo(19.5f, 9f); line(19.5f, 4f, 19.5f, 9f, 14.5f, 9f)
            }
            "quit" -> { lines.addArc(4.5f, 5f, 19.5f, 20f, -50f, 280f); line(12f, 3.5f, 12f, 11f) }
            "driver" -> {
                box(4f, 6f, 21f, 16f, 1.5f); ring(14.5f, 11f, 2.6f); line(4f, 4f, 4f, 20f); line(8f, 16.5f, 8f, 19f); line(12f, 16.5f, 12f, 19f)
            }
            "gamepad" -> {
                box(2f, 6.5f, 22f, 17.5f, 5.5f); line(5.5f, 12f, 10.5f, 12f); line(8f, 9.5f, 8f, 14.5f)
                dot(15f, 13.5f, 1.4f); dot(18f, 10.5f, 1.4f)
            }
            "pad" -> {
                line(9f, 3.5f, 15f, 3.5f, 15f, 9f, 20.5f, 9f, 20.5f, 15f, 15f, 15f, 15f, 20.5f, 9f, 20.5f, 9f, 15f, 3.5f, 15f, 3.5f, 9f, 9f, 9f)
                lines.close()
            }
            "folder" -> { line(3f, 6f, 9f, 6f, 11.5f, 8.5f, 21f, 8.5f, 21f, 19f, 3f, 19f); lines.close() }
            "chip" -> {
                box(6.5f, 6.5f, 17.5f, 17.5f, 1.5f); shapes.addRect(10f, 10f, 14f, 14f, Path.Direction.CW)
                for (p in PINS) {
                    line(p, 3f, p, 6f); line(p, 18f, p, 21f); line(3f, p, 6f, p); line(18f, p, 21f, p)
                }
            }
            "link" -> {
                line(10f, 7.5f, 7.5f, 7.5f); lines.arcTo(3f, 7.5f, 12f, 16.5f, 270f, -180f, false); lines.lineTo(10f, 16.5f)
                line(14f, 7.5f, 16.5f, 7.5f); lines.arcTo(12f, 7.5f, 21f, 16.5f, 270f, 180f, false); lines.lineTo(14f, 16.5f)
                line(8.5f, 12f, 15.5f, 12f)
            }
            "info" -> { dot(12f, 6f, 1.7f); line(12f, 11f, 12f, 19f) }
            "pause" -> { shapes.addRoundRect(6f, 5f, 10f, 19f, 1.4f, 1.4f, Path.Direction.CW); shapes.addRoundRect(14f, 5f, 18f, 19f, 1.4f, 1.4f, Path.Direction.CW) }
            "shuffle" -> {
                line(3f, 7f, 7f, 7f, 16f, 17f, 21f, 17f); line(3f, 17f, 7f, 17f, 9.5f, 14.2f); line(13.5f, 9.8f, 16f, 7f, 21f, 7f)
                line(18.5f, 4.5f, 21f, 7f, 18.5f, 9.5f); line(18.5f, 14.5f, 21f, 17f, 18.5f, 19.5f)
            }
            "sound" -> {
                line(4f, 9.5f, 7.5f, 9.5f, 12f, 5.5f, 12f, 18.5f, 7.5f, 14.5f, 4f, 14.5f); lines.close()
                lines.addArc(11f, 8.5f, 18f, 15.5f, -50f, 100f); lines.addArc(9f, 5f, 23f, 19f, -45f, 90f)
            }
            "haptics" -> {
                box(8f, 4f, 16f, 20f, 2f); line(5f, 8f, 5f, 16f); line(19f, 8f, 19f, 16f); line(2f, 10f, 2f, 14f); line(22f, 10f, 22f, 14f)
            }
            "download" -> { line(12f, 4f, 12f, 15f); line(7f, 10.5f, 12f, 15.5f, 17f, 10.5f); line(5f, 20f, 19f, 20f) }
            "check" -> line(5f, 12.5f, 10f, 17.5f, 19f, 7f)
            "close" -> { line(5.5f, 5.5f, 18.5f, 18.5f); line(18.5f, 5.5f, 5.5f, 18.5f) }
            "back" -> line(14.5f, 5f, 7.5f, 12f, 14.5f, 19f)
            "next" -> line(9.5f, 5f, 16.5f, 12f, 9.5f, 19f)
            "disc" -> { ring(12f, 12f, 9f); ring(12f, 12f, 2.4f); lines.addArc(6.4f, 6.4f, 17.6f, 17.6f, 190f, 70f); lines.addArc(6.4f, 6.4f, 17.6f, 17.6f, 10f, 70f) }
            "handheld" -> {
                box(2f, 6f, 22f, 18f, 4f); line(7f, 6f, 7f, 18f); line(17f, 6f, 17f, 18f); dot(4.6f, 10f, 1.1f); dot(19.4f, 14f, 1.1f)
            }
            "person" -> { ring(12f, 8f, 3.8f); lines.addArc(4.5f, 14f, 19.5f, 29f, 180f, 180f); line(4.5f, 21.4f, 19.5f, 21.4f) }
            "friends" -> {
                ring(9f, 8.2f, 3.4f); lines.addArc(2.8f, 14f, 15.2f, 26.4f, 180f, 180f)
                lines.addArc(13.4f, 5f, 19.6f, 11.2f, 250f, 220f); lines.addArc(13f, 14.6f, 21.6f, 25f, 285f, 75f)
            }
            "party" -> {
                ring(12f, 8f, 3.2f); lines.addArc(6f, 13.5f, 18f, 25.5f, 180f, 180f)
                lines.addArc(2.2f, 6.2f, 7.2f, 11.2f, 60f, 240f); lines.addArc(16.8f, 6.2f, 21.8f, 11.2f, -120f, 240f)
                lines.addArc(0.5f, 14.5f, 9.5f, 24f, 195f, 65f); lines.addArc(14.5f, 14.5f, 23.5f, 24f, -80f, 65f)
            }
            "add" -> { ring(10f, 8.2f, 3.6f); lines.addArc(3.5f, 14f, 16.5f, 26.5f, 180f, 180f); line(19f, 6f, 19f, 12f); line(16f, 9f, 22f, 9f) }
            "chat" -> {
                line(12f, 20.5f, 9f, 17f, 5f, 17f); lines.arcTo(3f, 13f, 7f, 17f, 90f, 90f, false); lines.lineTo(3f, 6f)
                lines.arcTo(3f, 4f, 7f, 8f, 180f, 90f, false); lines.lineTo(19f, 4f); lines.arcTo(17f, 4f, 21f, 8f, 270f, 90f, false)
                lines.lineTo(21f, 15f); lines.arcTo(17f, 13f, 21f, 17f, 0f, 90f, false); lines.lineTo(15f, 17f); lines.close()
                line(7.5f, 9f, 16.5f, 9f); line(7.5f, 12.5f, 13f, 12.5f)
            }
            "home" -> { line(3.5f, 11.5f, 12f, 4f, 20.5f, 11.5f); line(6f, 9.8f, 6f, 20f, 18f, 20f, 18f, 9.8f); line(10f, 20f, 10f, 14.5f, 14f, 14.5f, 14f, 20f) }
            "shelf" -> {
                box(3.5f, 4f, 8f, 17f, 1f); box(8f, 6.5f, 12.5f, 17f, 1f); line(14.6f, 7.2f, 18f, 6f, 21f, 15.8f, 17.6f, 17f); lines.close(); line(3f, 20.5f, 21f, 20.5f)
            }
            "report" -> {
                line(12f, 20.5f, 9f, 17f, 5f, 17f); lines.arcTo(3f, 13f, 7f, 17f, 90f, 90f, false); lines.lineTo(3f, 6f)
                lines.arcTo(3f, 4f, 7f, 8f, 180f, 90f, false); lines.lineTo(19f, 4f); lines.arcTo(17f, 4f, 21f, 8f, 270f, 90f, false)
                lines.lineTo(21f, 15f); lines.arcTo(17f, 13f, 21f, 17f, 0f, 90f, false); lines.lineTo(15f, 17f); lines.close()
                line(12f, 7f, 12f, 11f); dot(12f, 14f, 1.2f)
            }
            "share" -> { line(12f, 14f, 12f, 3.5f); line(8f, 7.5f, 12f, 3.5f, 16f, 7.5f); line(8f, 10.5f, 5f, 10.5f, 5f, 20.5f, 19f, 20.5f, 19f, 10.5f, 16f, 10.5f) }
            "bin" -> { line(4.5f, 6.5f, 19.5f, 6.5f); line(9f, 6.5f, 9.5f, 3.5f, 14.5f, 3.5f, 15f, 6.5f); line(6.5f, 6.5f, 7.5f, 20.5f, 16.5f, 20.5f, 17.5f, 6.5f); line(12f, 10.5f, 12f, 16.5f) }
            "log" -> { box(5f, 3.5f, 19f, 20.5f, 2f); line(8.5f, 8f, 15.5f, 8f); line(8.5f, 12f, 15.5f, 12f); line(8.5f, 16f, 12.5f, 16f) }
            "bell" -> {
                line(4.5f, 17f, 6.5f, 14.5f, 6.5f, 9.5f); lines.arcTo(6.5f, 4f, 17.5f, 15f, 180f, 180f, false); lines.lineTo(17.5f, 14.5f); lines.lineTo(19.5f, 17f); lines.close()
                lines.addArc(9.5f, 16.5f, 14.5f, 21.5f, 20f, 140f); line(12f, 4f, 12f, 2.8f)
            }
            // A ticket with a triangle on it.
            "pass" -> {
                line(4f, 6f, 20f, 6f); lines.arcTo(18f, 6f, 22f, 10f, 270f, 90f, false); lines.arcTo(19.5f, 9.5f, 24.5f, 14.5f, 270f, -180f, false)
                lines.arcTo(18f, 14f, 22f, 18f, 0f, 90f, false); lines.lineTo(4f, 18f); lines.arcTo(2f, 14f, 6f, 18f, 90f, 90f, false)
                lines.arcTo(-0.5f, 9.5f, 4.5f, 14.5f, 90f, -180f, false); lines.arcTo(2f, 6f, 6f, 10f, 180f, 90f, false); lines.close()
                shapes.moveTo(10f, 8.8f); shapes.lineTo(15.4f, 12f); shapes.lineTo(10f, 15.2f); shapes.close()
            }
            "store" -> { line(5f, 8.5f, 19f, 8.5f, 20f, 20.5f, 4f, 20.5f); lines.close(); lines.addArc(8f, 3.5f, 16f, 11.5f, 180f, 180f); lines.lineTo(16f, 11.5f); line(8f, 7.5f, 8f, 11.5f) }
            "search" -> { ring(10.5f, 10.5f, 6.5f); line(15.3f, 15.3f, 20.5f, 20.5f) }
            "volume" -> { speaker(); lines.addArc(9f, 8f, 17f, 16f, -45f, 90f); lines.addArc(7f, 5f, 21f, 19f, -45f, 90f) }
            "mute" -> { speaker(); line(16f, 9.5f, 21f, 14.5f); line(21f, 9.5f, 16f, 14.5f) }
            // In use, not in use, and muted by the user.
            "mic" -> { shapes.addRoundRect(8.5f, 2.5f, 15.5f, 14.5f, 3.5f, 3.5f, Path.Direction.CW); micStand() }
            "mic_off" -> { box(9f, 3f, 15f, 14f, 3f); micStand() }
            "mic_muted" -> { box(9f, 3f, 15f, 14f, 3f); micStand(); line(4f, 3.5f, 20f, 20.5f) }
            "camera" -> { line(4f, 7.5f, 7.5f, 7.5f, 9.3f, 4.5f, 14.7f, 4.5f, 16.5f, 7.5f, 20f, 7.5f); lines.arcTo(19f, 7.5f, 21f, 9.5f, 270f, 90f, false)
                lines.lineTo(21f, 19f); lines.lineTo(3f, 19f); lines.lineTo(3f, 8.5f); lines.close(); ring(12f, 13f, 3.4f) }
            "record" -> { ring(12f, 12f, 9f); dot(12f, 12f, 4.6f) }
            "library" -> { box(3.5f, 10f, 20.5f, 20.5f, 2f); line(5.5f, 6.5f, 18.5f, 6.5f); line(8f, 3f, 16f, 3f) }
            "remap" -> {
                line(4f, 8f, 19f, 8f); line(16f, 5f, 19f, 8f, 16f, 11f)
                line(20f, 16f, 5f, 16f); line(8f, 13f, 5f, 16f, 8f, 19f)
            }
        }
    }

    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private val PINS = floatArrayOf(9.5f, 14.5f)
        val NAMES = setOf("person", "friends", "party", "add", "chat", "home", "play", "save", "load", "slot", "fast", "swap", "picture", "wide", "scale", "gear", "restart", "quit",
            "driver", "gamepad", "folder", "chip", "link", "info", "download", "check", "pad", "remap", "pause", "shuffle", "sound", "haptics",
            "close", "back", "next", "disc", "handheld", "shelf", "report", "share", "bin", "log",
            "bell", "pass", "store", "search", "volume", "mute", "mic", "mic_off", "mic_muted", "camera", "record", "library")
    }
}

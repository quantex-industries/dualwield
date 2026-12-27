package dev.dualwield.emu

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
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

/** State-aware glass background for list rows. It has a small built-in margin, so rows can touch. */
fun Context.glassCard(): Drawable = GlassDrawable(resources.displayMetrics.density, GlassDrawable.Kind.CARD)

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
    val icons = items.map { item -> item.icon?.takeIf { it in IconDrawable.NAMES }?.let { IconDrawable(it, density) } }
    val iconColumn = icons.any { it != null }
    val rows = items.mapIndexed { i, item ->
        LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            setPadding(dp(14), dp(7), dp(16), dp(7))
            background = GlassDrawable(density, GlassDrawable.Kind.ROW)
            if (iconColumn) addView(ImageView(context).apply { setImageDrawable(icons[i]) },
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(14) })
            addView(TextView(context).apply {
                text = item.label; textSize = 17f; setTextColor(INK); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (item.value != null) addView(TextView(context).apply {
                text = item.value; textSize = 15f; setTextColor(INK_MUTED); gravity = Gravity.END
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END; maxWidth = dp(200)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
            setOnClickListener { dialog.close(item.action) }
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
        if (to != -2) rows.getOrNull(to)?.requestFocus()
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
    val scroll = dialog.scroller(TextView(this).apply {
        this.text = text; textSize = 16f; setTextColor(INK); setLineSpacing(0f, 1.15f)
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
private fun View.keepFocusInTouchMode() {
    isFocusable = true
    isFocusableInTouchMode = true
    defaultFocusHighlightEnabled = false
    setOnTouchListener { v, e -> if (e.actionMasked == MotionEvent.ACTION_UP && !v.isFocused) v.requestFocus(); false }
}

/** Full-screen transparent window with a centred glass panel. */
private class GlassDialog(private val host: Activity, maxWidthDp: Int, private val onClosed: () -> Unit) :
    Dialog(host, R.style.DualWield_Glass) {

    val panel = GlassPanel(host, host.dp(maxWidthDp))
    /** Handles navigation keys: (key code, is a repeat) -> handled. */
    var keys: (Int, Boolean) -> Boolean = { _, _ -> false }
    var cancelled: () -> Unit = {}
    private val root = FrameLayout(host)
    private var fallback: View? = null
    private var live = false
    private var armed = 0

    fun header(title: String, subtitle: String?) {
        panel.addView(TextView(host).apply {
            text = title; textSize = 21f; setTextColor(INK); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(host.dp(24), host.dp(16), host.dp(24), host.dp(if (subtitle == null) 10 else 0))
        })
        if (subtitle != null) panel.addView(TextView(host).apply {
            text = subtitle; textSize = 14f; setTextColor(INK_MUTED); maxLines = 3; ellipsize = TextUtils.TruncateAt.END
            setPadding(host.dp(24), host.dp(2), host.dp(24), host.dp(10))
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
                v.setPadding(gap + i.left, gap + i.top, gap + i.right, gap + i.bottom)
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
                blurBehindRadius = host.dp(18)
                blurred = true
            }
        }
        root.setBackgroundColor(if (blurred) 0x40042A44 else 0x73042A44)
        matchBars()
        // Not focusable while it is added, otherwise the system bars can flash over an immersive game.
        w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        live = true
        try { show() } catch (e: WindowManager.BadTokenException) { live = false; return }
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
        super.cancel()
        cancelled()
    }

    // Dialog's own dismiss listener is posted, which would run it after the item's action.
    override fun dismiss() {
        if (Looper.myLooper() != Looper.getMainLooper()) { Handler(Looper.getMainLooper()).post { dismiss() }; return }
        if (!live) return
        live = false
        super.dismiss()
        onClosed()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        val down = e.action == KeyEvent.ACTION_DOWN
        when (code) {
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_B -> {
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

private class GlassPanel(c: Context, private val maxWidth: Int) : LinearLayout(c) {
    init {
        orientation = VERTICAL
        background = c.glassPanel()
    }

    override fun onMeasure(w: Int, h: Int) =
        super.onMeasure(MeasureSpec.makeMeasureSpec(min(MeasureSpec.getSize(w), maxWidth), MeasureSpec.EXACTLY), h)
}

// ---------------------------------------------------------------- drawables

/** Rounded glass: vertical tint, glossy upper part, bright edge. Shaders change only with bounds or state. */
internal class GlassDrawable(private val density: Float, private val kind: Kind) : Drawable() {
    enum class Kind { PILL, CARD, ROW, PANEL }

    private class Look(val top: Int, val bottom: Int, val gloss: Int, val ring: Boolean = false)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2E04314F }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * density }
    private val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * density; color = INK }
    private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * density; color = -1 }
    private val body = RectF()
    private val shadow = RectF()
    private val shine = RectF()
    private val line = RectF()
    private val innerLine = RectF()
    private var radius = 0f
    private var look: Look? = restLook()

    private fun restLook() = when (kind) {
        Kind.PILL -> PILL
        Kind.CARD -> CARD_REST
        Kind.ROW -> null
        Kind.PANEL -> PANEL
    }

    private fun lookFor(focused: Boolean, pressed: Boolean, selected: Boolean): Look? = when {
        kind == Kind.PANEL -> PANEL
        kind == Kind.PILL && selected -> if (pressed) ON_PRESSED else if (focused) ON_FOCUSED else ON
        pressed -> if (focused) PRESSED_FOCUSED else PRESSED
        // ListView marks the row under the D-pad as selected, not focused.
        focused || (kind == Kind.CARD && selected) -> FOCUSED
        else -> restLook()
    }

    override fun isStateful() = kind != Kind.PANEL

    override fun onStateChange(state: IntArray): Boolean {
        var focused = false; var pressed = false; var selected = false
        for (s in state) when (s) {
            android.R.attr.state_focused -> focused = true
            android.R.attr.state_pressed -> pressed = true
            android.R.attr.state_selected -> selected = true
        }
        val next = lookFor(focused, pressed, selected)
        if (next === look) return false
        look = next
        build()
        invalidateSelf()
        return true
    }

    override fun onBoundsChange(b: Rect) = build()

    private fun build() {
        val k = look ?: return
        val b = bounds
        if (b.isEmpty) return
        val d = density
        val mx = if (kind == Kind.CARD) 3 * d else if (kind == Kind.PANEL) 0f else 2 * d
        val my = if (kind == Kind.CARD) 4 * d else mx
        body.set(b.left + mx, b.top + my, b.right - mx, b.bottom - my)
        val max = when (kind) { Kind.PILL -> 22f; Kind.PANEL -> 28f; else -> 16f } * d
        radius = min(max, body.height() / 2)
        shadow.set(body); shadow.offset(0f, 1.5f * d)
        fill.shader = LinearGradient(0f, body.top, 0f, body.bottom, k.top, k.bottom, Shader.TileMode.CLAMP)
        shine.set(body); shine.inset(2 * d, 2 * d)
        shine.bottom = shine.top + min(body.height() * 0.46f, 44 * d)
        // The gloss keeps a fifth of its strength at its lower end, which gives the crisp aqua edge.
        val low = (k.gloss and 0xFFFFFF) or (((k.gloss ushr 24) / 5) shl 24)
        gloss.shader = LinearGradient(0f, shine.top, 0f, shine.bottom, k.gloss, low, Shader.TileMode.CLAMP)
        line.set(body); line.inset(0.75f * d, 0.75f * d)
        edge.shader = LinearGradient(0f, body.top, 0f, body.bottom, 0xFFFFFFFF.toInt(), 0x73FFFFFF, Shader.TileMode.CLAMP)
        innerLine.set(body); innerLine.inset(2.6f * d, 2.6f * d)
    }

    override fun draw(c: Canvas) {
        val k = look ?: return
        val d = density
        if (kind == Kind.PILL || kind == Kind.CARD) c.drawRoundRect(shadow, radius, radius, shade)
        c.drawRoundRect(body, radius, radius, fill)
        val r = min(radius - 2 * d, shine.height() / 2)
        c.drawRoundRect(shine, r, r, gloss)
        if (k.ring) {
            c.drawRoundRect(innerLine, radius - 2.6f * d, radius - 2.6f * d, inner)
            c.drawRoundRect(line, radius - 0.75f * d, radius - 0.75f * d, outer)
        } else c.drawRoundRect(line, radius - 0.75f * d, radius - 0.75f * d, edge)
    }

    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        val PANEL = Look(0xE6F4FCFF.toInt(), 0xE6D9F0FA.toInt(), 0x8CFFFFFF.toInt())
        val PILL = Look(0xFAF4FCFF.toInt(), 0xF0B9E3F5.toInt(), 0xCCFFFFFF.toInt())
        val CARD_REST = Look(0xBFFFFFFF.toInt(), 0x80EAF8FF.toInt(), 0x80FFFFFF.toInt())
        val FOCUSED = Look(0xFFA6E8FF.toInt(), 0xFF74D2F7.toInt(), 0x8CFFFFFF.toInt(), true)
        val PRESSED = Look(0xFF7CD0F2.toInt(), 0xFF7CD0F2.toInt(), 0x40FFFFFF)
        val PRESSED_FOCUSED = Look(0xFF7CD0F2.toInt(), 0xFF7CD0F2.toInt(), 0x40FFFFFF, true)
        // White text sits on these, so the gloss stays faint.
        val ON = Look(0xFF0864A2.toInt(), 0xFF0A72B0.toInt(), 0x1FFFFFFF)
        val ON_FOCUSED = Look(0xFF0864A2.toInt(), 0xFF0A72B0.toInt(), 0x1FFFFFFF, true)
        val ON_PRESSED = Look(0xFF004B80.toInt(), 0xFF00558C.toInt(), 0x1AFFFFFF, true)
    }
}

/** Sky, light ribbons, soft bubbles and green hills. Everything is light, so INK and INK_MUTED stay readable. */
class AeroBackground(private val density: Float) : Drawable() {
    private val sky = Paint(Paint.DITHER_FLAG)
    private val back = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val front = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    // Unit-circle shaders, scaled by the canvas for every bubble.
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, 0x99FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
    }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, intArrayOf(0x1AFFFFFF, 0x2EFFFFFF, 0x8CFFFFFF.toInt(), 0x33FFFFFF),
            floatArrayOf(0f, 0.7f, 0.95f, 1f), Shader.TileMode.CLAMP)
    }
    private val hillBack = Path()
    private val hillFront = Path()
    private val ribbon = Path()

    override fun onBoundsChange(b: Rect) {
        if (b.isEmpty) return
        val l = b.left.toFloat(); val t = b.top.toFloat(); val r = b.right.toFloat(); val e = b.bottom.toFloat()
        val w = r - l; val h = e - t
        sky.shader = LinearGradient(0f, t, 0f, e, intArrayOf(SKY_TOP, 0xFFD2F2FD.toInt(), 0xFFEFFCFF.toInt(), 0xFFC9F3E6.toInt()),
            floatArrayOf(0f, 0.45f, 0.75f, 1f), Shader.TileMode.CLAMP)
        ribbonPaint.shader = LinearGradient(l, 0f, r, 0f, intArrayOf(0x00FFFFFF, 0x73FFFFFF, 0x1AFFFFFF), null, Shader.TileMode.CLAMP)
        ribbon.apply {
            rewind()
            moveTo(l, t + h * 0.62f)
            cubicTo(l + w * 0.3f, t + h * 0.30f, l + w * 0.6f, t + h * 0.75f, r, t + h * 0.22f)
            lineTo(r, t + h * 0.36f)
            cubicTo(l + w * 0.62f, t + h * 0.84f, l + w * 0.32f, t + h * 0.44f, l, t + h * 0.70f)
            close()
        }
        back.shader = LinearGradient(0f, t + h * 0.80f, 0f, e, 0xFFC4F0C0.toInt(), 0xFFA9E6B4.toInt(), Shader.TileMode.CLAMP)
        hillBack.apply {
            rewind()
            moveTo(l, t + h * 0.93f)
            cubicTo(l + w * 0.25f, t + h * 0.92f, l + w * 0.55f, t + h * 0.78f, r, t + h * 0.84f)
            lineTo(r, e); lineTo(l, e); close()
        }
        front.shader = LinearGradient(0f, t + h * 0.85f, 0f, e, 0xFFCDF3A6.toInt(), HILL_BOTTOM, Shader.TileMode.CLAMP)
        hillFront.apply {
            rewind()
            moveTo(l, t + h * 0.86f)
            cubicTo(l + w * 0.30f, t + h * 0.84f, l + w * 0.55f, t + h * 0.97f, r, t + h * 0.95f)
            lineTo(r, e); lineTo(l, e); close()
        }
    }

    override fun draw(c: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        c.drawRect(b, sky)
        disc(c, b.left + b.width() * 0.82f, b.top + b.height() * 0.05f, b.width() * 0.38f, glow)
        c.drawPath(ribbon, ribbonPaint)
        c.drawPath(hillBack, back)
        c.drawPath(hillFront, front)
        var i = 0
        while (i < BUBBLES.size) {
            val x = b.left + b.width() * BUBBLES[i]
            val y = b.top + b.height() * BUBBLES[i + 1]
            val r = BUBBLES[i + 2] * density
            if (BUBBLES[i + 3] > 0) {
                disc(c, x, y, r, bubble)
                disc(c, x - r * 0.36f, y - r * 0.42f, r * 0.34f, glow)
            } else disc(c, x, y, r, glow)
            i += 4
        }
    }

    private fun disc(c: Canvas, x: Float, y: Float, r: Float, p: Paint) {
        val s = c.save()
        c.translate(x, y)
        c.scale(r, r)
        c.drawCircle(0f, 0f, 1f, p)
        c.restoreToCount(s)
    }

    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE

    private companion object {
        const val SKY_TOP = 0xFF9EDCF6.toInt()      // also bg_top in styles.xml
        const val HILL_BOTTOM = 0xFFA6E07E.toInt()  // also bg_bottom in styles.xml
        // x and y as fractions, radius in dp, 1 for a bubble with a rim or 0 for a soft light
        val BUBBLES = floatArrayOf(
            0.08f, 0.20f, 46f, 1f, 0.16f, 0.36f, 18f, 1f, 0.04f, 0.52f, 26f, 0f, 0.27f, 0.10f, 30f, 0f,
            0.38f, 0.24f, 12f, 1f, 0.55f, 0.14f, 22f, 1f, 0.70f, 0.32f, 54f, 0f, 0.93f, 0.30f, 38f, 1f,
            0.86f, 0.48f, 14f, 1f, 0.97f, 0.62f, 60f, 0f, 0.78f, 0.74f, 28f, 1f, 0.62f, 0.86f, 12f, 1f,
            0.22f, 0.78f, 34f, 1f, 0.12f, 0.90f, 16f, 1f, 0.45f, 0.66f, 40f, 0f, 0.90f, 0.90f, 20f, 1f,
        )
    }
}

/** A glossy coloured orb with a white symbol, drawn from paths on a 24 by 24 grid. */
internal class IconDrawable(private val name: String, private val density: Float) : Drawable() {
    private val orb = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density; color = 0xB3FFFFFF.toInt() }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = -1; style = Paint.Style.STROKE; strokeWidth = 2f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = -1 }
    private val lines = Path()
    private val shapes = Path()
    private val shine = RectF()
    private val size = (34 * density).toInt()

    init { shape() }

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size

    override fun onBoundsChange(b: Rect) {
        if (b.isEmpty) return
        val base = when (name) {
            "play", "check" -> 0xFF2C8A35.toInt()
            "fast", "restart" -> 0xFFC05F00.toInt()
            "quit" -> 0xFFC93A32.toInt()
            "swap", "picture", "scale" -> 0xFF00838F.toInt()
            else -> 0xFF0B74BA.toInt()
        }
        val t = b.top.toFloat(); val h = b.height().toFloat(); val w = b.width().toFloat()
        orb.shader = LinearGradient(0f, t, 0f, t + h, base, lighter(base), Shader.TileMode.CLAMP)
        shine.set(b.left + w * 0.17f, t + h * 0.05f, b.right - w * 0.17f, t + h * 0.48f)
        gloss.shader = LinearGradient(0f, shine.top, 0f, shine.bottom, 0x80FFFFFF.toInt(), 0x0DFFFFFF, Shader.TileMode.CLAMP)
    }

    private fun lighter(c: Int): Int {
        fun up(v: Int) = v + (255 - v) / 5
        return Color.rgb(up(Color.red(c)), up(Color.green(c)), up(Color.blue(c)))
    }

    override fun draw(c: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val r = min(b.width(), b.height()) / 2f
        c.drawCircle(b.exactCenterX(), b.exactCenterY(), r, orb)
        c.drawOval(shine, gloss)
        c.drawCircle(b.exactCenterX(), b.exactCenterY(), r - density / 2, rim)
        val s = c.save()
        val k = r * 2 * 0.62f / 24f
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
            "check" -> line(5f, 12.5f, 10f, 17.5f, 19f, 7f)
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
        val NAMES = setOf("play", "save", "load", "slot", "fast", "swap", "picture", "scale", "gear", "restart", "quit",
            "driver", "gamepad", "folder", "chip", "link", "info", "check", "pad", "remap")
    }
}

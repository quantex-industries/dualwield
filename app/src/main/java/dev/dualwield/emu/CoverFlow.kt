package dev.dualwield.emu

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Path
import android.graphics.Shader
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/** The first level of Settings: all categories, one of them chosen. */
internal abstract class SettingsHome(c: Context) : ViewGroup(c) {
    var index = 0
        protected set
    /** Shows the focus ring. Off while the user touches the screen. */
    var ring = false
        set(v) { if (field != v) { field = v; repaint() } }

    abstract fun repaint()
    abstract fun glass(f: Frost, width: Int, height: Int)
    abstract fun choose(i: Int, smooth: Boolean)
    /** Handles a direction. Returns true if the choice moved. */
    abstract fun move(code: Int, repeat: Boolean): Boolean
    /** Where the card of a category is, in the coordinates of this view. */
    abstract fun place(i: Int, out: RectF)
    abstract fun corner(): Float
    /** 0: at rest, 1: made room for the open category. */
    abstract fun away(k: Float)
    abstract fun hide(i: Int)
}

/** What is printed on a card: a lit lens with the symbol, the name, and on large cards a short note. */
internal class CardFace(c: Context, private val cat: SettingsCategory, w: Int, h: Int, private val large: Boolean) {
    private val d = c.resources.displayMetrics.density
    private val r = if (large) min(w * 0.25f, h * 0.2f) else min(w * 0.27f, h * 0.27f)
    private val cx = w / 2f
    private val cy = if (large) h * 0.335f else h * 0.38f
    private val icon = IconDrawable(cat.icon, -1).apply { val s = (r * 0.54f).toInt(); setBounds((cx - s).toInt(), (cy - s).toInt(), (cx + s).toInt(), (cy + s).toInt()) }
    private val ghost = IconDrawable(cat.icon, 0x0FFFFFFF).apply { setBounds((w * 0.36f).toInt(), (h * 0.44f).toInt(), (w * 1.18f).toInt(), (h * 1.1f).toInt()) }
    private val body = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = LinearGradient(cx - r * 0.6f, cy - r, cx + r * 0.6f, cy + r, mix(cat.color, -1, 0.22f), mix(cat.color, 0xFF000000.toInt(), 0.42f), Shader.TileMode.CLAMP)
    }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = RadialGradient(cx, cy, r * 1.9f, intArrayOf(cat.color and 0xFFFFFF or 0x66000000, cat.color and 0xFFFFFF or 0x24000000, cat.color and 0xFFFFFF), floatArrayOf(0.4f, 0.7f, 1f), Shader.TileMode.CLAMP)
    }
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = LinearGradient(0f, cy - r, 0f, cy + r * 0.1f, 0x73FFFFFF, 0x05FFFFFF, Shader.TileMode.CLAMP)
    }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.3f * d
        shader = LinearGradient(cx - r * 0.5f, cy - r, cx + r * 0.5f, cy + r, intArrayOf(0xE6FFFFFF.toInt(), 0x1AFFFFFF, 0x80FFFFFF.toInt()), null, Shader.TileMode.CLAMP)
    }
    private val inside = Path().apply { addRoundRect(2 * d, 2 * d, w - 2 * d, h - 2 * d, 32 * d, 32 * d, Path.Direction.CW) }
    private val margin = (if (large) 18 else 6) * d
    private val title = text(c, cat.title, if (large) (w / d / 11.5f).coerceIn(19f, 28f) else 14f, if (large) 750 else 600, INK, (w - 2 * margin).toInt(), if (large) 1 else 2)
    private val note = if (large) text(c, cat.note, (w / d / 20f).coerceIn(13f, 16f), 450, 0xD9FFFFFF.toInt(), (w - 2 * margin).toInt(), 2) else null
    private val titleY = if (large) cy + r + (h - cy - r - title.height - note!!.height - 7 * d) * 0.46f
        else cy + r + (h - cy - r - title.height) * 0.42f

    fun draw(c: Canvas) {
        if (large) { val s = c.save(); c.clipPath(inside); ghost.draw(c); c.restoreToCount(s) }
        c.drawCircle(cx, cy, r * 1.9f, halo)
        c.drawCircle(cx, cy, r, body)
        c.drawOval(cx - r * 0.74f, cy - r * 0.95f, cx + r * 0.74f, cy + r * 0.1f, gloss)
        c.drawCircle(cx, cy, r - edge.strokeWidth / 2, edge)
        icon.draw(c)
        val s = c.save()
        c.translate(margin, titleY)
        title.draw(c)
        note?.let { c.translate(0f, title.height + 7 * d); it.draw(c) }
        c.restoreToCount(s)
    }

    private fun text(c: Context, s: String, size: Float, weight: Int, color: Int, w: Int, lines: Int): StaticLayout {
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Type.of(c, weight, size >= 20f)
            textSize = size * c.resources.displayMetrics.scaledDensity
            if (size >= 19f) letterSpacing = -0.02f
            this.color = color
        }
        // A long word gets smaller instead of being cut.
        val longest = if (lines == 1) p.measureText(s) else s.split(' ').maxOf(p::measureText)
        if (longest > w) p.textSize *= w / longest * 0.99f
        return StaticLayout.Builder.obtain(s, 0, s.length, p, max(1, w)).setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false)
            .setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END).setLineSpacing(0f, 1.08f).build()
    }
}

internal fun mix(a: Int, b: Int, k: Float): Int {
    fun part(s: Int) = ((a shr s and 255) * (1 - k) + (b shr s and 255) * k).toInt() shl s
    return -0x1000000 or part(16) or part(8) or part(0)
}

/**
 * One pane of glass with a [CardFace]. A large card is drawn flat into a layer, together with its focus ring and its
 * reflection, and only that finished picture is turned in space. This keeps text sharp and turning cheap.
 */
@SuppressLint("ViewConstructor")
internal class GlassCard(c: Context, private val home: SettingsHome, private val at: Int, private val cat: SettingsCategory, private val large: Boolean) : View(c) {
    private val d = resources.displayMetrics.density
    private val glass = FrostedGlass(c, cat.color, if (large) 0.34f else 0.30f, if (large) 0.36f else 0.26f)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d; color = -1 }
    private val box = RectF()       // in this view
    private val flat = RectF()      // the same size at 0, 0
    private val line = RectF()
    private var depth = 0f
    private val fade = Paint().apply { blendMode = BlendMode.DST_IN }
    private var face: CardFace? = null
    val corner get() = (if (large) 34 else 26) * d
    /** Room for the focus ring. */
    val pad = if (large) (9 * d).toInt() else 0

    /** Set by the cover flow: how far the card is turned, how dark it is, and where it is in the window. */
    var turn = 0f
    var shade = 0f
    var windowX = 0f
    var windowY = 0f

    init {
        contentDescription = "${cat.title}. ${cat.note}"
        defaultFocusHighlightEnabled = false
        setWillNotDraw(false)
        if (large) setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun outerHeight(card: Int) = pad + card + (GAP * d + card * REFLECTION).toInt()

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    fun glass(f: Frost, width: Int, height: Int) { glass.set(f, width, height); invalidate() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (w == 0 || h == 0) return
        val cw = w - 2 * pad
        val ch = if (large) ((h - pad - GAP * d) / (1 + REFLECTION)).roundToInt() else h
        box.set(pad.toFloat(), pad.toFloat(), (pad + cw).toFloat(), (pad + ch).toFloat())
        flat.set(0f, 0f, cw.toFloat(), ch.toFloat())
        face = CardFace(context, cat, cw, ch, large)
        depth = ch * REFLECTION
        fade.shader = LinearGradient(0f, 0f, 0f, depth, intArrayOf(0x73000000, 0x26000000, 0), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
    }

    /** The lower part of the card upside down, fading out. Works because a large card has a layer of its own. */
    private fun reflect(c: Canvas) {
        val s = c.save()
        c.translate(pad.toFloat(), box.bottom + GAP * d)
        c.clipRect(0f, 0f, flat.width(), depth)
        c.translate(0f, flat.height())
        c.scale(1f, -1f)
        glass.draw(c, flat, corner, windowX + pad, windowY + pad, turn)
        face?.draw(c)
        c.scale(1f, -1f)
        c.translate(0f, -flat.height())
        c.drawRect(0f, 0f, flat.width(), depth, fade)
        c.restoreToCount(s)
    }

    override fun onDraw(c: Canvas) {
        glass.draw(c, box, corner, windowX, windowY, turn)
        val f = c.save()
        c.translate(pad.toFloat(), pad.toFloat())
        face?.draw(c)
        c.restoreToCount(f)
        if (isPressed) { shadow.color = 0x24FFFFFF; c.drawRoundRect(box, corner, corner, shadow) }
        if (shade > 0.01f) { shadow.color = (shade * 255).toInt() shl 24; c.drawRoundRect(box, corner, corner, shadow) }
        if (home.ring && home.index == at) {
            line.set(box); line.inset(-4.5f * d, -4.5f * d)
            c.drawRoundRect(line, corner + 4.5f * d, corner + 4.5f * d, ring)
        }
        if (large) reflect(c)
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    private companion object { const val REFLECTION = 0.42f; const val GAP = 8 }
}

/**
 * Glass cards in a ring, the chosen one facing the user and the others turned towards it, with a reflection on black.
 * [moved] runs when the cards moved, and [open] when the front card was chosen.
 */
@SuppressLint("ViewConstructor")
internal class CoverFlow(c: Context, cats: List<SettingsCategory>, private val moved: () -> Unit, private val open: (Int) -> Unit) : SettingsHome(c) {
    private val d = resources.displayMetrics.density
    private val cards = cats.mapIndexed { i, cat ->
        GlassCard(c, this, i, cat, true).apply { setOnClickListener { if (i == index) open(i) else go(i) } }
    }
    private val order = IntArray(cards.size)
    private val dots = Paint(Paint.ANTI_ALIAS_FLAG)
    private val animate = android.animation.ValueAnimator.areAnimatorsEnabled()
    private var pos = 0f            // counts on after a full round
    private var speed = 0f          // cards per second
    private var target = 0f
    private var running = false
    private var last = 0L
    private var gone = 0f
    private var hidden = -1
    private var cardW = 0
    private var cardH = 0
    private var midY = 0f
    private var tall = true
    /** Space taken by the header. */
    var head = 0
        set(v) { if (field != v) { field = v; requestLayout() } }

    init {
        clipChildren = false
        setWillNotDraw(false)
        isChildrenDrawingOrderEnabled = true
        for (v in cards) addView(v)
    }

    override fun glass(f: Frost, width: Int, height: Int) { for (v in cards) v.glass(f, width, height) }

    override fun repaint() { for (v in cards) v.invalidate() }

    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
        setMeasuredDimension(w, h)
        tall = h > w
        val room = h - head - paddingBottom
        if (tall) {
            cardW = min(w * 0.66f, room * 0.5f / 1.3f).toInt()
            cardH = (cardW * 1.3f).toInt()
            midY = head + room * 0.42f
        } else {
            cardH = min(room * 0.72f, w * 0.44f).toInt()
            cardW = (cardH * 0.92f).toInt()
            midY = head + 8 * d + cardH / 2f
        }
        val a = MeasureSpec.makeMeasureSpec(cardW + 2 * cards[0].pad, MeasureSpec.EXACTLY); val b = MeasureSpec.makeMeasureSpec(cards[0].outerHeight(cardH), MeasureSpec.EXACTLY)
        for (v in cards) v.measure(a, b)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val pad = cards[0].pad
        val x = (width - cardW) / 2 - pad; val y = (midY - cardH / 2f).toInt() - pad
        // The same feeling of depth on every screen: the eye is a bit over two card widths away.
        val distance = 2.3f * cardW * resources.displayMetrics.densityDpi / 72f
        for (v in cards) {
            v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
            v.pivotX = pad + cardW / 2f; v.pivotY = pad + cardH / 2f
            v.cameraDistance = distance
        }
        arrange()
    }

    /** How many cards [i] is to the right of the middle, the short way round. */
    private fun offset(i: Int): Float {
        val n = cards.size.toFloat()
        val o = (i - pos) % n
        return if (o > n / 2) o - n else if (o < -n / 2) o + n else o
    }

    private fun card(p: Float) = Math.floorMod(p.roundToInt(), cards.size)

    /** 1 for the card in the middle, 0 for its neighbours and all others. */
    fun front(i: Int) = max(0f, 1 - abs(offset(i)))

    /** Puts every card where it belongs for the current position. Only moves views; nothing is laid out again. */
    private fun arrange() {
        if (cardW == 0) return
        val near = cardW * if (tall) 0.74f else 0.90f
        val next = cardW * if (tall) 0.36f else 0.52f
        for (i in cards.indices) {
            val v = cards[i]
            val off = offset(i)
            val t = off.coerceIn(-1f, 1f)
            val far = abs(off)
            val shown = far < 4.5f && i != hidden && !(gone >= 1f)
            v.visibility = if (shown) VISIBLE else INVISIBLE
            if (!shown) continue
            v.translationX = t * near + (off - t) * next + sign(off) * gone * width * 0.55f * min(1f, far)
            v.rotationY = -t * TURN
            val k = (1 - 0.15f * abs(t)) * (1 - 0.06f * gone)
            v.scaleX = k; v.scaleY = k
            v.alpha = min(1f, 5f - far) * (1 - gone)
            v.shade = 0.34f * abs(t) + 0.12f * (far - abs(t)).coerceIn(0f, 3f)
            v.windowX = v.left + v.translationX
            v.windowY = v.top.toFloat()
            // The ones at the back hardly change, so their pictures stay as they are.
            if (far < 2f || v.turn != t) { v.turn = t; v.invalidate() }
        }
        invalidate()
        moved()
    }

    /** Furthest cards first, so the front one covers them. */
    override fun getChildDrawingOrder(count: Int, n: Int): Int {
        if (n == 0) {
            for (k in 0 until count) {
                var at = k
                while (at > 0 && abs(offset(order[at - 1])) < abs(offset(k))) { order[at] = order[at - 1]; at-- }
                order[at] = k
            }
        }
        return order[n]
    }

    override fun onDraw(c: Canvas) {
        val gap = 14 * d
        // Upright: below the reflection. Lying: there is only room between the title and the close button.
        val y = if (tall) midY + cardH * 0.94f + 34 * d else head - 28 * d
        var x = width / 2f - gap * (cards.size - 1) / 2
        for (i in cards.indices) {
            val near = front(i)
            dots.color = ((70 + 185 * near) * (1 - gone)).toInt() shl 24 or 0xFFFFFF
            c.drawRoundRect(x - (3 + 5 * near) * d, y - 3 * d, x + (3 + 5 * near) * d, y + 3 * d, 3 * d, 3 * d, dots)
            x += gap
        }
    }

    override fun place(i: Int, out: RectF) {
        val v = cards[i]
        out.set((v.left + v.pad).toFloat(), (v.top + v.pad).toFloat(), (v.left + v.pad + cardW).toFloat(), (v.top + v.pad + cardH).toFloat())
    }

    override fun corner() = cards[0].corner
    override fun away(k: Float) { gone = k; arrange() }
    override fun hide(i: Int) { hidden = i; arrange() }

    // ------------------------------------------------------------ movement

    private fun near(i: Int) {
        if (i == index) return
        index = i
        Feedback.give(Feedback.Kind.MOVE)
        repaint()
    }

    override fun choose(i: Int, smooth: Boolean) {
        target = (pos + offset(i)).roundToInt().toFloat()
        if (smooth && animate) start() else { pos = target; speed = 0f; index = i; arrange() }
    }

    override fun move(code: Int, repeat: Boolean): Boolean {
        val step = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> 1
            else -> return false
        }
        go(Math.floorMod(index + step, cards.size))
        return true
    }

    private fun go(i: Int) { byHand = false; near(i); choose(i, true) }

    private fun start() {
        if (running) return
        running = true
        last = AnimationUtils.currentAnimationTimeMillis()
        removeCallbacks(tick)
        postOnAnimation(tick)
    }

    /** A spring pulls to the target card and keeps the speed of the finger, so a flick glides and then settles. */
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = AnimationUtils.currentAnimationTimeMillis()
            // Small steps keep the spring steady when a frame comes late.
            val time = min(0.1f, (now - last) / 1000f)
            val steps = 1 + (time / 0.006f).toInt()
            val dt = time / steps
            last = now
            repeat(steps) {
                speed += ((target - pos) * 150f - speed * 21f) * dt
                pos += speed * dt
            }
            val done = abs(target - pos) < 0.0015f && abs(speed) < 0.02f
            if (done) { pos = target; speed = 0f; running = false }
            if (byHand) near(card(pos))
            if (done) byHand = false
            arrange()
            if (!done) postOnAnimation(this)
        }
    }

    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private var tracker: VelocityTracker? = null
    private var downX = 0f
    private var downPos = 0f
    private var dragging = false
    private var byHand = false      // the card in the middle becomes the chosen one while gliding

    private fun perCard() = cardW * 0.72f

    override fun onInterceptTouchEvent(e: MotionEvent) = track(e)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean { track(e); return true }

    /** Returns true if the finger moves the cards. */
    private fun track(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracker?.recycle()
                tracker = VelocityTracker.obtain().apply { addMovement(e) }
                // A finger on moving cards stops them.
                dragging = running && abs(speed) > 1f
                if (dragging) { running = false; speed = 0f }
                downX = e.x; downPos = pos
            }
            MotionEvent.ACTION_MOVE -> { tracker?.addMovement(e); drag(e) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracker?.addMovement(e)
                // A very quick flick can end without a move in between.
                if (e.actionMasked == MotionEvent.ACTION_UP) drag(e)
                val flick = dragging
                if (flick) {
                    tracker?.computeCurrentVelocity(1000)
                    val v = if (e.actionMasked == MotionEvent.ACTION_UP) -(tracker?.xVelocity ?: 0f) / perCard() else 0f
                    val to = (pos + v.coerceIn(-14f, 14f) * 0.22f).roundToInt()
                    // A quick flick always reaches the next card.
                    val from = downPos.roundToInt()
                    val goal = if (to == from && abs(v) > 1.4f) from + sign(v).toInt() else to
                    byHand = true
                    speed = v.coerceIn(-24f, 24f)
                    target = goal.toFloat()
                    if (animate) start() else { pos = target; speed = 0f; near(card(pos)); arrange() }
                }
                dragging = false
                tracker?.recycle(); tracker = null
                return flick
            }
        }
        return dragging
    }

    private fun drag(e: MotionEvent) {
        if (!dragging && abs(e.x - downX) > slop) {
            dragging = true; running = false; speed = 0f
            downX += sign(e.x - downX) * slop; downPos = pos
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (!dragging) return
        pos = downPos - (e.x - downX) / perCard()
        near(card(pos))
        arrange()
    }

    override fun onDetachedFromWindow() { running = false; super.onDetachedFromWindow() }

    private companion object { const val TURN = 50f }
}

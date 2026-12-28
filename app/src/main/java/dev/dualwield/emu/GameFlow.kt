package dev.dualwield.emu

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * A cover with its reflection. Both are drawn flat into a layer, and only that finished picture is turned in space,
 * which keeps turning cheap.
 */
@SuppressLint("ViewConstructor")
private class Album(c: Context) : View(c) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val flat = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1C1C1E.toInt() }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * d }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d; color = -1 }
    private val fade = Paint().apply { blendMode = BlendMode.DST_IN }
    private val dark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val line = RectF()
    private val matrix2 = Matrix()
    private var picture: Bitmap? = null
    var game: Store.Game? = null
        private set
    var ring = false
        set(v) { if (field != v) { field = v; invalidate() } }
    /** How dark, 0 to 1. */
    var shade = 0f
        set(v) { if (abs(field - v) > 0.004f || v == 0f && field != 0f) { field = v; invalidate() } }

    init { setLayerType(LAYER_TYPE_HARDWARE, null); defaultFocusHighlightEnabled = false; isFocusable = false }

    fun show(g: Store.Game) {
        if (game?.file == g.file) return
        game = g
        contentDescription = "${g.title}, ${g.system.label}"
        set(null)
        Art.load(context, g) { if (game?.file == g.file) set(it) }
    }

    private fun set(b: Bitmap?) {
        picture = b
        paint.shader = b?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        fit()
        invalidate()
    }

    private fun fit() {
        val b = picture ?: return
        val k = max(box.width() / b.width, box.height() / b.height)
        matrix2.setScale(k, k)
        matrix2.postTranslate(box.left, box.top)
        paint.shader?.setLocalMatrix(matrix2)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val size = w - 2 * pad(d)
        box.set(pad(d), pad(d), pad(d) + size, pad(d) + size)
        rim.shader = LinearGradient(0f, 0f, w * 0.5f, size, intArrayOf(0x80FFFFFF.toInt(), 0x14FFFFFF, 0x4DFFFFFF), null, Shader.TileMode.CLAMP)
        fade.shader = LinearGradient(0f, 0f, 0f, size * REFLECTION, intArrayOf(0x59000000, 0x14000000, 0), floatArrayOf(0f, 0.35f, 0.94f), Shader.TileMode.CLAMP)
        fit()
    }

    private fun cover(c: Canvas) {
        c.drawRoundRect(box, R * d, R * d, if (picture == null) flat else paint)
        line.set(box); line.inset(rim.strokeWidth / 2, rim.strokeWidth / 2)
        c.drawRoundRect(line, R * d, R * d, rim)
        if (shade > 0.01f) { dark.color = (shade * 255).toInt() shl 24; c.drawRoundRect(box, R * d, R * d, dark) }
    }

    override fun onDraw(c: Canvas) {
        cover(c)
        if (ring) { line.set(box); line.inset(-4 * d, -4 * d); c.drawRoundRect(line, (R + 4) * d, (R + 4) * d, ringPaint) }
        val deep = box.height() * REFLECTION
        val top = box.bottom + GAP * d
        val s = c.save()
        c.translate(0f, top)
        c.clipRect(0f, 0f, width.toFloat(), deep)
        c.scale(1f, -1f)
        c.translate(0f, -box.bottom)
        cover(c)
        c.restoreToCount(s)
        val f = c.save()
        c.translate(0f, top)
        c.drawRect(-2f, 0f, width + 2f, deep + 4 * d, fade)
        c.restoreToCount(f)
    }

    companion object {
        const val REFLECTION = 0.4f
        private const val GAP = 5
        private const val R = 12
        /** Room for the focus ring. */
        fun pad(d: Float) = 8 * d
        fun outer(card: Int, d: Float) = (pad(d) + card + GAP * d + card * REFLECTION).toInt()
    }
}

/** Covers in space. Only the ones near the front exist, so the size of the library does not matter. */
@SuppressLint("ViewConstructor")
private class Flow(c: Context, private val near: (Int) -> Unit, private val open: (Int) -> Unit, private val hold: (Int) -> Unit) : ViewGroup(c) {
    private val d = resources.displayMetrics.density
    private var games = listOf<Store.Game>()
    private val made = HashMap<Int, Album>()
    private val spare = ArrayDeque<Album>()
    private var order = arrayListOf<Int>()
    private val animate = android.animation.ValueAnimator.areAnimatorsEnabled()
    var index = 0
        private set
    var ring = false
        set(v) { field = v; for ((i, a) in made) a.ring = v && i == index }
    private var pos = 0f
    private var speed = 0f          // covers per second
    private var target = 0f
    private var running = false
    private var last = 0L
    private var card = 0

    init { clipChildren = false; isChildrenDrawingOrderEnabled = true }

    fun show(list: List<Store.Game>, at: Int) {
        games = list
        for (a in made.values) { a.visibility = INVISIBLE; spare += a }
        made.clear()
        running = false; speed = 0f
        index = at.coerceIn(0, max(0, list.size - 1))
        pos = index.toFloat(); target = pos
        arrange()
    }

    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
        setMeasuredDimension(w, h)
        // The reflection may run below this view, behind the texts.
        card = min(h - 2 * Album.pad(d), w * 0.42f).toInt()
        for (i in 0 until childCount) measure(getChildAt(i))
    }

    private fun measure(v: View) = v.measure(MeasureSpec.makeMeasureSpec((card + 2 * Album.pad(d)).toInt(), MeasureSpec.EXACTLY),
        MeasureSpec.makeMeasureSpec(Album.outer(card, d), MeasureSpec.EXACTLY))

    private fun place(v: View) {
        val x = (width - v.measuredWidth) / 2; val y = ((height - card) / 2 - Album.pad(d)).toInt()
        v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
        v.pivotX = v.measuredWidth / 2f; v.pivotY = Album.pad(d) + card / 2f
        // The same feeling of depth on every screen: the eye is a bit over two covers away.
        v.cameraDistance = 2.3f * card * resources.displayMetrics.densityDpi / 72f
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) place(getChildAt(i))
        arrange()
    }

    /** Puts every cover where it belongs. Only moves views; nothing is laid out again. */
    private fun arrange() {
        if (card == 0 || width == 0) return
        val next = card * 0.34f
        val reach = ((width / 2f - card * 0.72f) / next).toInt().coerceIn(1, 8) + 2
        val middle = pos.roundToInt()
        val from = max(0, middle - reach); val to = min(games.size - 1, middle + reach)
        for (i in made.keys.filter { it !in from..to }) made.remove(i)!!.let { it.visibility = INVISIBLE; spare += it }
        for (i in from..to) {
            val v = made.getOrPut(i) {
                val a = spare.removeLastOrNull() ?: Album(context).also { a ->
                    addViewInLayout(a, -1, LayoutParams(-2, -2), true)
                    a.setOnClickListener { val at = at(a); if (at == index) open(at) else if (at >= 0) go(at) }
                    a.setOnLongClickListener { val at = at(a); if (at >= 0) { go(at); hold(at) }; true }
                }
                measure(a); place(a)
                a.show(games[i]); a.visibility = VISIBLE
                a
            }
            v.ring = ring && i == index
            val off = i - pos
            val t = off.coerceIn(-1f, 1f)
            v.translationX = t * card * 0.78f + (off - t) * next
            v.rotationY = -t * TURN
            val k = 1 - 0.14f * abs(t)
            v.scaleX = k; v.scaleY = k
            val far = abs(off)
            v.alpha = min(1f, reach - 0.5f - far).coerceAtLeast(0f)
            v.shade = 0.28f * abs(t) + 0.08f * (far - abs(t)).coerceIn(0f, 4f)
        }
        invalidate()
    }

    private fun at(a: Album) = made.entries.firstOrNull { it.value === a }?.key ?: -1

    /** Furthest covers first, so the front one is above them. */
    override fun getChildDrawingOrder(count: Int, n: Int): Int {
        if (n == 0) {
            val far = HashMap<Int, Float>()
            for ((i, a) in made) far[indexOfChild(a)] = abs(i - pos)
            order = ArrayList((0 until count).sortedByDescending { far[it] ?: 999f })
        }
        return order[n]
    }

    private fun turn(i: Int) {
        if (i == index || i !in games.indices) return
        index = i
        Feedback.give(Feedback.Kind.MOVE)
        for ((k, a) in made) a.ring = ring && k == i
        near(i)
    }

    fun go(i: Int) {
        if (i !in games.indices) return
        byHand = false
        turn(i)
        target = i.toFloat()
        if (animate && width > 0) start() else { pos = target; speed = 0f; arrange() }
    }

    private fun start() {
        if (running) return
        running = true
        last = AnimationUtils.currentAnimationTimeMillis()
        removeCallbacks(tick)
        postOnAnimation(tick)
    }

    /** A spring pulls to the target and keeps the speed of the finger, so a flick glides and then settles. */
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = AnimationUtils.currentAnimationTimeMillis()
            // Small steps keep the spring steady when a frame comes late.
            val time = min(0.1f, (now - last) / 1000f)
            val steps = 1 + (time / 0.006f).toInt()
            val dt = time / steps
            last = now
            repeat(steps) { speed += ((target - pos) * 150f - speed * 21f) * dt; pos += speed * dt }
            val done = abs(target - pos) < 0.0015f && abs(speed) < 0.02f
            if (done) { pos = target; speed = 0f; running = false }
            if (byHand) turn(pos.roundToInt().coerceIn(0, games.size - 1))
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
    private var byHand = false      // the cover in the middle becomes the chosen one while gliding

    private fun perCard() = card * 0.5f

    override fun onInterceptTouchEvent(e: MotionEvent) = track(e)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean { track(e); return true }

    /** Returns true if the finger moves the covers. */
    private fun track(e: MotionEvent): Boolean {
        if (games.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracker?.recycle()
                tracker = VelocityTracker.obtain().apply { addMovement(e) }
                // A finger on moving covers stops them.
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
                    val to = (pos + v.coerceIn(-60f, 60f) * 0.2f).roundToInt()
                    // A quick flick always reaches the next cover.
                    val from = downPos.roundToInt()
                    val goal = if (to == from && abs(v) > 1.4f) from + sign(v).toInt() else to
                    byHand = true
                    speed = v.coerceIn(-40f, 40f)
                    target = goal.coerceIn(0, games.size - 1).toFloat()
                    if (animate) start() else { pos = target; speed = 0f; turn(pos.roundToInt()); arrange() }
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
        val p = downPos - (e.x - downX) / perCard()
        val end = (games.size - 1).toFloat()
        // Past the ends it gives way less and less.
        pos = if (p < 0) p * 0.3f else if (p > end) end + (p - end) * 0.3f else p
        turn(pos.roundToInt().coerceIn(0, games.size - 1))
        arrange()
    }

    override fun onDetachedFromWindow() { running = false; super.onDetachedFromWindow() }

    private companion object { const val TURN = 58f }
}

/** The library as covers to flick through, for a screen held sideways. Below the front cover are its name and its saves. */
@SuppressLint("ViewConstructor")
class GameFlow(c: Context, private val host: LibraryHost) : FrameLayout(c), LibraryView {
    private val light = HeroView(c, true)
    private val flow = Flow(c, ::front, { host.play(games[it]) }, { host.menu(games[it]) })
    private val title = c.label("", 23f, 800).apply { gravity = Gravity.CENTER }
    private val meta = c.label("", 13f, 500, INK_MUTED).apply { gravity = Gravity.CENTER }
    private val shots = LinearLayout(c).apply { gravity = Gravity.CENTER; clipChildren = false; clipToPadding = false }
    private val texts = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
        clipChildren = false; clipToPadding = false
        addView(title, LinearLayout.LayoutParams(-1, -2))
        addView(meta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(6) })
        addView(shots, LinearLayout.LayoutParams(-1, c.dp(SHOT)).apply { topMargin = c.dp(10); bottomMargin = c.dp(4) })
    }
    private var games = listOf<Store.Game>()
    private var saves = mapOf<File, List<Save>>()
    private var chosen: File? = null
    private var ring = false
    private var shot = -1           // the save that has the focus
    private var armed = false
    private val covered = Rect()

    init {
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        clipChildren = false
        addView(light, LayoutParams(-1, -1))
        addView(flow, LayoutParams(-1, -1))
        addView(texts, LayoutParams(-1, -2, Gravity.BOTTOM))
    }

    override fun room(r: Rect) { covered.set(r); fit() }

    /** The covers get what the dock above and the texts below leave. */
    private fun fit() {
        val c = context
        val low = c.dp(23 + 8 + 13 + 10 + SHOT + 22) + covered.bottom
        flow.layoutParams = LayoutParams(-1, -1).apply { setMargins(covered.left, covered.top, covered.right, low) }
        texts.layoutParams = LayoutParams(-1, low, Gravity.BOTTOM).apply { leftMargin = covered.left; rightMargin = covered.right }
        texts.setPadding(c.dp(20), 0, c.dp(20), covered.bottom + c.dp(12))
    }

    override fun show(shelves: List<Shelf>, games: List<Store.Game>, saves: Map<File, List<Save>>, fresh: Boolean) {
        this.games = games; this.saves = saves
        val at = if (fresh) 0 else games.indexOfFirst { it.file == chosen }.coerceAtLeast(0)
        flow.show(games, at)
        chosen = null
        if (games.isEmpty()) { light.show(null); texts.visibility = INVISIBLE } else { texts.visibility = VISIBLE; front(at) }
    }

    override fun pick(g: Store.Game) {
        val i = games.indexOfFirst { it.file == g.file }
        if (i < 0) { chosen = g.file; return }
        if (i != flow.index) flow.go(i) else front(i)
    }

    private fun front(i: Int) {
        val g = games.getOrNull(i) ?: return
        if (g.file == chosen) return
        chosen = g.file
        light.show(g)
        title.text = g.title
        val s = PlayTime.seconds(context, g)
        meta.text = listOfNotNull(g.system.label, if (s >= 60) "${PlayTime.text(s)} played" else null, "${i + 1} of ${games.size}").joinToString("  ·  ")
        shot = -1
        shots.removeAllViews()
        shots.visibility = if (saves[g.file].isNullOrEmpty()) GONE else VISIBLE
        for (v in saves[g.file].orEmpty()) shots.addView(CoverView(context, 9).apply {
            if (v.picture != null) show(v) else show(g)
            contentDescription = "Continue from ${v.label}"
            setOnClickListener { host.play(g, v.slot) }
        }, LinearLayout.LayoutParams(context.dp(SHOT * 16 / 9), context.dp(SHOT)).apply { marginStart = context.dp(5); marginEnd = context.dp(5) })
        mark()
        host.chosen(g)
    }

    private fun mark() {
        val on = ring && isFocused
        flow.ring = on && shot < 0
        for (i in 0 until shots.childCount) shots.getChildAt(i).apply {
            val me = on && i == shot
            foreground = if (me) GradientDrawable().apply { cornerRadius = context.dp(9).toFloat(); setStroke(context.dp(3), INK) } else null
            animate().scaleX(if (me) 1.12f else 1f).scaleY(if (me) 1.12f else 1f).setDuration(160).start()
        }
        val v = saves[chosen].orEmpty().getOrNull(shot)
        if (v != null) meta.text = "Continue from ${v.label}"
    }

    private fun step(code: Int): Boolean {
        if (!ring) { ring = true; mark(); if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) return true }
        val by = if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> { if (shot < 0) return false; val i = flow.index; shot = -1; chosen = null; front(i) }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (shot >= 0 || shots.childCount == 0) return true; shot = 0; mark() }
            else -> if (shot < 0) { flow.go((flow.index + by).coerceIn(0, games.size - 1)); return true }
                else { if (shot + by !in 0 until shots.childCount) return true; shot += by; mark() }
        }
        Feedback.give(Feedback.Kind.MOVE)
        return true
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean = when (code) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { armed = false; games.isNotEmpty() && step(code) }
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (e.repeatCount == 0) armed = true; true }
        else -> super.onKeyDown(code, e)
    }

    override fun onKeyUp(code: Int, e: KeyEvent): Boolean = when (code) {
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
            val g = games.getOrNull(flow.index)
            if (armed && !e.isCanceled && g != null) {
                if (!ring) { ring = true; mark() } else host.play(g, saves[g.file].orEmpty().getOrNull(shot)?.slot ?: 0)
            }
            armed = false
            true
        }
        else -> super.onKeyUp(code, e)
    }

    override fun onFocusChanged(on: Boolean, direction: Int, from: Rect?) {
        super.onFocusChanged(on, direction, from)
        if (on && direction in setOf(FOCUS_UP, FOCUS_DOWN, FOCUS_LEFT, FOCUS_RIGHT)) ring = true
        mark()
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && ring) { ring = false; shot = -1; mark() }
        return super.dispatchTouchEvent(e)
    }

    private companion object { const val SHOT = 46 }
}

package dev.dualwield.emu

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.min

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

/** What is printed on a card: a lit lens with the symbol, and the name. */
internal class CardFace(c: Context, private val cat: SettingsCategory, w: Int, h: Int) {
    private val d = c.resources.displayMetrics.density
    private val r = min(w * 0.27f, h * 0.27f)
    private val cx = w / 2f
    private val cy = h * 0.38f
    private val icon = IconDrawable(cat.icon, -1).apply { val s = (r * 0.54f).toInt(); setBounds((cx - s).toInt(), (cy - s).toInt(), (cx + s).toInt(), (cy + s).toInt()) }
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
    private val margin = 6 * d
    private val title = text(c, cat.title, 14f, 600, (w - 2 * margin).toInt())
    private val titleY = cy + r + (h - cy - r - title.height) * 0.42f

    fun draw(c: Canvas) {
        c.drawCircle(cx, cy, r * 1.9f, halo)
        c.drawCircle(cx, cy, r, body)
        c.drawOval(cx - r * 0.74f, cy - r * 0.95f, cx + r * 0.74f, cy + r * 0.1f, gloss)
        c.drawCircle(cx, cy, r - edge.strokeWidth / 2, edge)
        icon.draw(c)
        val s = c.save()
        c.translate(margin, titleY)
        title.draw(c)
        c.restoreToCount(s)
    }

    private fun text(c: Context, s: String, size: Float, weight: Int, w: Int): StaticLayout {
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Type.of(c, weight, false)
            textSize = size * c.resources.displayMetrics.scaledDensity
            color = INK
        }
        // A long word gets smaller instead of being cut.
        val longest = s.split(' ').maxOf(p::measureText)
        if (longest > w) p.textSize *= w / longest * 0.99f
        return StaticLayout.Builder.obtain(s, 0, s.length, p, max(1, w)).setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false)
            .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setLineSpacing(0f, 1.08f).build()
    }
}

internal fun mix(a: Int, b: Int, k: Float): Int {
    fun part(s: Int) = ((a shr s and 255) * (1 - k) + (b shr s and 255) * k).toInt() shl s
    return -0x1000000 or part(16) or part(8) or part(0)
}

/** One pane of glass with a [CardFace]. */
@SuppressLint("ViewConstructor")
internal class GlassCard(c: Context, private val home: SettingsHome, private val at: Int, private val cat: SettingsCategory) : View(c) {
    private val d = resources.displayMetrics.density
    private val glass = FrostedGlass(c, cat.color, 0.30f, 0.26f)
    private val press = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d; color = -1 }
    private val box = RectF()
    private val line = RectF()
    private var face: CardFace? = null
    val corner get() = 26 * d
    /** Where the card is in the window. */
    var windowX = 0f
    var windowY = 0f

    init {
        contentDescription = "${cat.title}. ${cat.note}"
        defaultFocusHighlightEnabled = false
        setWillNotDraw(false)
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    fun glass(f: Frost, width: Int, height: Int) { glass.set(f, width, height); invalidate() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (w == 0 || h == 0) return
        box.set(0f, 0f, w.toFloat(), h.toFloat())
        face = CardFace(context, cat, w, h)
    }

    override fun onDraw(c: Canvas) {
        glass.draw(c, box, corner, windowX, windowY)
        face?.draw(c)
        if (isPressed) c.drawRoundRect(box, corner, corner, press)
        if (home.ring && home.index == at) {
            line.set(box); line.inset(-4.5f * d, -4.5f * d)
            c.drawRoundRect(line, corner + 4.5f * d, corner + 4.5f * d, ring)
        }
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
}

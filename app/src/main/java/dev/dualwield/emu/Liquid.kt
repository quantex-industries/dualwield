package dev.dualwield.emu

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.math.min

/** Records what it draws, so [LiquidGlass] views placed above it can bend and blur that picture. */
class Backdrop(c: Context) : FrameLayout(c) {
    val picture = RenderNode("backdrop")
    private val lenses = ArrayList<View>()

    fun attach(v: View) { lenses += v }

    override fun dispatchDraw(c: Canvas) {
        if (!c.isHardwareAccelerated) { super.dispatchDraw(c); return }
        picture.setPosition(0, 0, width, height)
        val rec = picture.beginRecording()
        try { super.dispatchDraw(rec) } finally { picture.endRecording() }
        c.drawRenderNode(picture)
    }

    override fun onDescendantInvalidated(child: View, target: View) {
        super.onDescendantInvalidated(child, target)
        for (l in lenses) l.invalidate()
    }
}

/**
 * A piece of glass over a [Backdrop]. Android 13 and later: a lens shader bends the picture at the rim, splits its
 * colours slightly and adds a highlight. Android 12: blur only. Older versions: a tinted panel.
 */
open class LiquidGlass(c: Context, private val backdrop: Backdrop, private val corner: Float = 999f, private val solid: Boolean = false, private val dark: Boolean = false) : FrameLayout(c) {
    private val d = resources.displayMetrics.density
    private val lens = RenderNode("lens")
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * d }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * d; color = -1 }
    private val box = RectF()
    private val here = IntArray(2)
    private val there = IntArray(2)
    private var radius = 0f
    /** Shows the focus ring, for views that keep a focus of their own. */
    var ringed = false
        set(v) { if (field != v) { field = v; invalidate() } }

    init {
        setWillNotDraw(false)
        defaultFocusHighlightEnabled = false
        backdrop.attach(this)
        elevation = 10 * d
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, radius); o.alpha = 0.6f }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        radius = min(corner * d, min(w, h) / 2f)
        rim.shader = LinearGradient(0f, 0f, w * 0.35f, h.toFloat(), intArrayOf(0xB3FFFFFF.toInt(), 0x26FFFFFF, 0x59FFFFFF), null, Shader.TileMode.CLAMP)
        invalidateOutline()
        if (w > 0 && h > 0 && Build.VERSION.SDK_INT >= 31) lens.setRenderEffect(effect(w.toFloat(), h.toFloat()))
    }

    private fun effect(w: Float, h: Float): RenderEffect {
        val blur = RenderEffect.createBlurEffect(7 * d, 7 * d, Shader.TileMode.CLAMP)
        if (Build.VERSION.SDK_INT < 33) return blur
        val shader = RuntimeShader(LENS).apply {
            setFloatUniform("size", w, h)
            setFloatUniform("radius", radius)
            setFloatUniform("bezel", min(18 * d, min(w, h) / 2.2f))
            setFloatUniform("strength", 22 * d)
        }
        return RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"), blur)
    }

    override fun onDraw(c: Canvas) {
        box.set(0f, 0f, width.toFloat(), height.toFloat())
        val live = !solid && Build.VERSION.SDK_INT >= 31 && c.isHardwareAccelerated && backdrop.picture.hasDisplayList()
        if (live) {
            getLocationInWindow(here)
            backdrop.getLocationInWindow(there)
            lens.setPosition(0, 0, width, height)
            val rec = lens.beginRecording()
            rec.translate((there[0] - here[0]).toFloat(), (there[1] - here[1]).toFloat())
            rec.drawRenderNode(backdrop.picture)
            lens.endRecording()
            val s = c.save()
            if (Build.VERSION.SDK_INT < 33) c.clipPath(android.graphics.Path().apply { addRoundRect(box, radius, radius, android.graphics.Path.Direction.CW) })
            c.drawRenderNode(lens)
            c.restoreToCount(s)
        }
        tint.color = when {
            solid -> if (isPressed) 0xFFD5D5DA.toInt() else -1
            isPressed || isSelected -> 0x4DFFFFFF
            live -> if (dark) 0x8C101012.toInt() else if (Build.VERSION.SDK_INT >= 33) 0 else 0x99202024.toInt()
            else -> 0xE62C2C2E.toInt()
        }
        c.drawRoundRect(box, radius, radius, tint)
        box.inset(rim.strokeWidth / 2, rim.strokeWidth / 2)
        c.drawRoundRect(box, radius, radius, rim)
        if (isFocused || ringed) {
            box.inset(d, d)
            ring.color = if (solid) ACCENT else -1
            c.drawRoundRect(box, radius, radius, ring)
        }
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    /** Glass gives a little under the finger and springs back. */
    override fun dispatchSetPressed(pressed: Boolean) {
        super.dispatchSetPressed(pressed)
        if (!isClickable) return
        val k = if (!pressed) 1f else if (width > 180 * d) 0.97f else 0.92f
        animate().scaleX(k).scaleY(k).setDuration(if (pressed) 90 else 260)
            .setInterpolator(if (pressed) DecelerateInterpolator() else OvershootInterpolator(2.4f)).start()
    }

    private companion object {
        const val LENS = """
            uniform shader content;
            uniform float2 size;
            uniform float radius;
            uniform float bezel;
            uniform float strength;
            float edge(float2 p) {
                float2 q = abs(p) - size * 0.5 + radius;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
            }
            half4 main(float2 at) {
                float2 p = at - size * 0.5;
                float d = edge(p);
                if (d > 0.5) return half4(0.0);
                float2 e = float2(1.0, 0.0);
                float2 n = float2(edge(p + e.xy) - edge(p - e.xy), edge(p + e.yx) - edge(p - e.yx));
                n = n / max(length(n), 0.001);
                float t = clamp(1.0 + d / bezel, 0.0, 1.0);
                float bend = 1.0 - sqrt(max(0.0, 1.0 - t * t));
                float2 off = -n * bend * strength;
                half4 mid = content.eval(at + off);
                half3 c = half3(content.eval(at + off * 1.12).r, mid.g, content.eval(at + off * 0.88).b);
                half grey = dot(c, half3(0.3, 0.59, 0.11));
                // Smoked: dark enough for white labels over any cover, but still visible on black.
                c = clamp(mix(half3(grey), c, 1.4), 0.0, 1.0) * 0.42 + 0.10;
                float shine = pow(t, 5.0) * abs(dot(n, normalize(float2(-0.6, -0.8))));
                c += half3(shine * 0.38);
                half a = half(clamp(0.5 - d, 0.0, 1.0));
                return half4(clamp(c, 0.0, 1.0) * a, a);
            }
        """
    }
}

/** Round glass button with a symbol, and a caption for actions that a symbol alone does not explain. */
fun Context.glassButton(b: Backdrop, icon: String, name: String, size: Int, caption: Boolean = false, solid: Boolean = false, focus: Boolean = false, onClick: () -> Unit): View {
    val button = LiquidGlass(this, b, solid = solid).apply {
        val s = dp(size)
        addView(ImageView(context).apply { setImageDrawable(IconDrawable(icon, if (solid) BG else INK)) },
            FrameLayout.LayoutParams(s * 46 / 100, s * 46 / 100, Gravity.CENTER))
        contentDescription = name
        setOnClickListener { Feedback.give(Feedback.Kind.TAP); onClick() }
        isFocusable = focus  // off on the lower screen, which is touch only
    }
    if (!caption) return button.apply { layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)) }
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false; clipToPadding = false
        setPadding(0, dp(12), 0, dp(4))
        addView(button, LinearLayout.LayoutParams(dp(size), dp(size)))
        addView(label(name, 12f, 500, INK_MUTED).apply { setPadding(0, dp(10), 0, 0); gravity = Gravity.CENTER })
        tag = button
    }
}

/** Wide glass button with a symbol and a word. */
class GlassPill(c: Context, b: Backdrop, symbol: String, text: String, solid: Boolean = false, onClick: () -> Unit) : LiquidGlass(c, b, solid = solid) {
    val icon = ImageView(c).apply { setImageDrawable(IconDrawable(symbol, if (solid) BG else ACCENT)) }
    val label = c.label(text, 15f, 600, if (solid) BG else INK)

    init {
        addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER
            addView(icon, LinearLayout.LayoutParams(c.dp(18), c.dp(18)))
            addView(label, LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(8) })
        }, LayoutParams(-2, -2, Gravity.CENTER))
        contentDescription = text
        setOnClickListener { Feedback.give(Feedback.Kind.TAP); onClick() }
        isFocusable = false
    }
}

/** Glass tab bar. The bright lozenge slides to the chosen tab. */
class GlassTabs(c: Context, b: Backdrop, names: List<String>, private val onPick: (Int) -> Unit) : LiquidGlass(c, b) {
    private val row = object : LinearLayout(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun dispatchDraw(canvas: Canvas) {
            r.set(left0, 0f, right0, height.toFloat())
            paint.color = 0x2EFFFFFF
            canvas.drawRoundRect(r, r.height() / 2, r.height() / 2, paint)
            super.dispatchDraw(canvas)
        }
    }
    private var left0 = 0f
    private var right0 = 0f
    private var at = 0
    private var slide: android.animation.ValueAnimator? = null

    init {
        row.setWillNotDraw(false)
        names.forEachIndexed { i, n ->
            row.addView(c.label(n, 14f, 600).apply {
                gravity = Gravity.CENTER
                setPadding(c.dp(15), 0, c.dp(15), 0)
                minWidth = c.dp(48)
                setOnClickListener { Feedback.give(Feedback.Kind.TAB); onPick(i) }
            }, LinearLayout.LayoutParams(-2, c.dp(44)))
        }
        addView(row, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { setMargins(c.dp(5), c.dp(5), c.dp(5), c.dp(5)) })
        row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> move(false) }
    }

    fun pick(i: Int) { at = i; move(true) }
    fun tab(i: Int): View = row.getChildAt(i)

    private fun move(animate: Boolean) {
        val v = row.getChildAt(at) ?: return
        val l0 = left0; val r0 = right0
        val l1 = v.left.toFloat(); val r1 = v.right.toFloat()
        for (i in 0 until row.childCount) (row.getChildAt(i) as android.widget.TextView).setTextColor(if (i == at) ACCENT else INK)
        slide?.cancel()
        if (!animate || r0 == 0f) { left0 = l1; right0 = r1; row.invalidate(); return }
        slide = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { val k = it.animatedValue as Float; left0 = l0 + (l1 - l0) * k; right0 = r0 + (r1 - r0) * k; row.invalidate() }
            start()
        }
    }
}

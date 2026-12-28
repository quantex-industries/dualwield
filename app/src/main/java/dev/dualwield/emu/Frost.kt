package dev.dualwield.emu

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min

/**
 * One small, blurred copy of the window, taken when Settings opens. All glass on that screen bends this copy, so moving
 * the glass costs one shader pass and no blur. [LiquidGlass] is for glass over a picture that keeps changing.
 */
internal class Frost(private val sharp: Bitmap, private val soft: Bitmap) {
    private val fit = Matrix()

    /** [soft] for the body of the glass, sharp for its rim, both stretched over a window of this size. */
    fun shader(blurred: Boolean, width: Int, height: Int): BitmapShader {
        val b = if (blurred) soft else sharp
        fit.setScale(width.toFloat() / b.width, height.toFloat() / b.height)
        return BitmapShader(b, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR).apply {
            setLocalMatrix(fit)
            if (Build.VERSION.SDK_INT >= 33) filterMode = BitmapShader.FILTER_MODE_LINEAR
        }
    }

    companion object {
        /** Calls [done] on the main thread, with a plain dark picture if the window can not be read. */
        fun take(a: Activity, done: (Frost) -> Unit) {
            val main = Handler(Looper.getMainLooper())
            val v = a.window.decorView
            val copy = Bitmap.createBitmap(max(1, v.width / 4), max(1, v.height / 4), Bitmap.Config.ARGB_8888)
            fun finish(ok: Boolean) {
                if (!ok) copy.eraseColor(Color.BLACK)
                thread { make(copy).let { main.post { done(it) } } }
            }
            try { PixelCopy.request(a.window, copy, { finish(it == PixelCopy.SUCCESS) }, main) } catch (e: IllegalArgumentException) { finish(false) }
        }

        /** The same for the picture of a game, which is not part of its window. Also gives the picture itself. */
        fun take(v: SurfaceView, done: (Frost, Bitmap) -> Unit) {
            val main = Handler(Looper.getMainLooper())
            val copy = Bitmap.createBitmap(max(1, v.width / 2), max(1, v.height / 2), Bitmap.Config.ARGB_8888)
            fun finish(ok: Boolean) {
                if (!ok) copy.eraseColor(Color.BLACK)
                thread { make(Bitmap.createScaledBitmap(copy, max(1, copy.width / 2), max(1, copy.height / 2), true)).let { main.post { done(it, copy) } } }
            }
            if (v.width <= 0 || !v.holder.surface.isValid) { finish(false); return }
            try { PixelCopy.request(v, copy, { finish(it == PixelCopy.SUCCESS) }, main) } catch (e: IllegalArgumentException) { finish(false) }
        }

        private fun make(copy: Bitmap): Frost {
            val small = Bitmap.createScaledBitmap(copy, max(1, copy.width / 3), max(1, copy.height / 3), true)
            return Frost(blur(copy, 2), blur(small, 7))
        }

        /** Three box blurs look like one Gaussian blur. */
        private fun blur(b: Bitmap, radius: Int): Bitmap {
            val w = b.width; val h = b.height
            var from = IntArray(w * h)
            var to = IntArray(w * h)
            b.getPixels(from, 0, w, 0, 0, w, h)
            repeat(3) {
                box(from, to, w, h, radius, false); box(to, from, w, h, radius, true)
            }
            return Bitmap.createBitmap(from, w, h, Bitmap.Config.ARGB_8888)
        }

        private fun box(from: IntArray, to: IntArray, w: Int, h: Int, radius: Int, down: Boolean) {
            val lines = if (down) w else h
            val length = if (down) h else w
            val step = if (down) w else 1
            val n = radius * 2 + 1
            for (l in 0 until lines) {
                val start = if (down) l else l * w
                var r = 0; var g = 0; var b = 0
                for (i in -radius..radius) { val p = from[start + i.coerceIn(0, length - 1) * step]; r += p shr 16 and 255; g += p shr 8 and 255; b += p and 255 }
                for (i in 0 until length) {
                    to[start + i * step] = -0x1000000 or (r / n shl 16) or (g / n shl 8) or (b / n)
                    val p = from[start + min(length - 1, i + radius + 1) * step]
                    val q = from[start + max(0, i - radius) * step]
                    r += (p shr 16 and 255) - (q shr 16 and 255); g += (p shr 8 and 255) - (q shr 8 and 255); b += (p and 255) - (q and 255)
                }
            }
        }
    }
}

/**
 * Draws one piece of liquid glass over a [Frost]. Android 13 and later: a lens that bends the picture, splits its colours
 * at the rim and catches the light. Below: the blurred picture with a tint and a light rim. Drawing allocates nothing.
 */
internal class FrostedGlass(c: Context, private val tint: Int, private val strength: Float, private val gain: Float) {
    private val d = c.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val veil = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * d }
    private val line = RectF()
    private var lens: RuntimeShader? = null
    private var flat: BitmapShader? = null
    private val shift = Matrix()
    private val base = Matrix()
    private var veilHeight = 0f

    fun set(f: Frost, width: Int, height: Int) {
        if (Build.VERSION.SDK_INT >= 33) lens = RuntimeShader(GLASS).apply {
            setInputShader("soft", f.shader(true, width, height))
            setInputShader("sharp", f.shader(false, width, height))
            setFloatUniform("tint", Color.red(tint) / 255f, Color.green(tint) / 255f, Color.blue(tint) / 255f)
            setFloatUniform("amount", strength)
            setFloatUniform("gain", gain)
            setFloatUniform("px", d)
            fill.shader = this
        } else flat = f.shader(true, width, height).also { it.getLocalMatrix(base); fill.shader = it }
    }

    /** [x], [y]: where the canvas starts in the window. [turn]: how far the glass is turned, -1 to 1, which moves the light on it. */
    fun draw(c: Canvas, r: RectF, corner: Float, x: Float, y: Float, turn: Float = 0f) {
        val radius = min(corner, min(r.width(), r.height()) / 2)
        val s = lens
        if (Build.VERSION.SDK_INT >= 33 && s != null) {
            s.setFloatUniform("at", r.centerX(), r.centerY())
            s.setFloatUniform("origin", x, y)
            s.setFloatUniform("size", r.width(), r.height())
            s.setFloatUniform("radius", radius)
            s.setFloatUniform("turn", turn)
            c.drawRoundRect(r, radius, radius, fill)
            return
        }
        flat?.let { shift.set(base); shift.postTranslate(-x, -y); it.setLocalMatrix(shift) } ?: run { fill.color = 0xFF1C1C1E.toInt() }
        c.drawRoundRect(r, radius, radius, fill)
        veil.color = 0xA6141416.toInt()
        c.drawRoundRect(r, radius, radius, veil)
        if (veilHeight != r.height()) {
            veilHeight = r.height()
            rim.shader = LinearGradient(0f, r.top, r.width() * 0.3f, r.bottom, intArrayOf(0x99FFFFFF.toInt(), 0x1FFFFFFF, 0x4DFFFFFF), null, Shader.TileMode.CLAMP)
        }
        veil.color = tint and 0xFFFFFF or ((strength * 200).toInt() shl 24)
        c.drawRoundRect(r, radius, radius, veil)
        line.set(r); line.inset(rim.strokeWidth / 2, rim.strokeWidth / 2)
        c.drawRoundRect(line, radius, radius, rim)
    }

    private companion object {
        const val GLASS = """
            uniform shader soft;
            uniform shader sharp;
            uniform float2 at;
            uniform float2 origin;
            uniform float2 size;
            uniform float radius;
            uniform float turn;
            uniform float px;
            uniform float amount;
            uniform float gain;
            uniform float3 tint;
            float edge(float2 p) {
                float2 q = abs(p) - size * 0.5 + radius;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
            }
            half4 main(float2 xy) {
                float2 p = xy - at;
                float d = edge(p);
                if (d > 1.0) return half4(0.0);
                float2 e = float2(1.0, 0.0);
                float2 n = float2(edge(p + e.xy) - edge(p - e.xy), edge(p + e.yx) - edge(p - e.yx));
                n = n / max(length(n), 0.001);
                // A thick pane with a round rim: flat in the middle, and steeper the closer it gets to the edge.
                float bezel = min(30.0 * px, min(size.x, size.y) * 0.3);
                float t = clamp(1.0 + d / bezel, 0.0, 1.0);
                float bend = 1.0 - sqrt(max(0.0, 1.0 - t * t));
                float2 off = -n * bend * bezel * 2.2 - p * 0.06;
                float2 w = xy + origin;
                float3 body = soft.eval(w + off).rgb;
                float3 clear = float3(sharp.eval(w + off * 1.16).r, sharp.eval(w + off).g, sharp.eval(w + off * 0.84).b);
                float3 c = mix(body, clear, smoothstep(0.25, 0.95, t) * 0.85);
                float grey = dot(c, float3(0.3, 0.59, 0.11));
                c = clamp(mix(float3(grey), c, 1.5), 0.0, 1.0);
                c = c * mix(gain, min(1.0, gain * 1.9), t * t);
                // Its own colour is stronger at the top left, where the light comes in.
                float2 u = p / size;
                float lit = clamp(0.62 - u.x * 0.35 - u.y * 0.75, 0.0, 1.2);
                c += tint * amount * (0.35 + lit) + 0.045;
                // Light that slides over the front when the glass turns.
                float band = (u.x + u.y * 0.45 + 0.42 + turn * 0.95) / 0.16;
                c += 0.075 * exp(-band * band);
                float2 light = normalize(float2(-0.55 - turn * 0.8, -0.8));
                float side = dot(n, light);
                float line = smoothstep(2.4 * px, 0.4 * px, -d);
                c += line * (0.10 + 0.72 * pow(max(side, 0.0), 1.6) + 0.42 * pow(max(-side, 0.0), 2.5));
                c += pow(t, 4.0) * (0.17 * max(side, 0.0) + 0.09 * max(-side, 0.0)) * (0.5 + tint);
                // A little grain, so dark blends show no steps on OLED.
                c += (fract(sin(dot(xy, float2(12.9898, 78.233))) * 43758.547) - 0.5) / 200.0;
                float a = clamp(0.5 - d, 0.0, 1.0);
                return half4(half3(clamp(c, 0.0, 1.0) * a), half(a));
            }
        """
    }
}

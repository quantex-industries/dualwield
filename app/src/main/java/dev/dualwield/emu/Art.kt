package dev.dualwield.emu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Cover art that never leaves the device: a picture the user already has, the icon inside a DS game,
 * art from iiSU or ES-DE, or an original design drawn from the title. The same title always gives the same design.
 */
object Art {
    const val SIZE = 480
    /** Width of portrait art divided by its height. */
    const val PORTRAIT = 0.58f
    private const val TALL = 828
    private val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(k: String, v: Bitmap) = v.byteCount
    }
    private val pool = Executors.newFixedThreadPool(2)
    private val ui = Handler(Looper.getMainLooper())

    private val PALETTES = arrayOf(
        intArrayOf(0xFFFF2D6F.toInt(), 0xFFFF8A3D.toInt(), 0xFF5A1BFF.toInt()), intArrayOf(0xFF00C2FF.toInt(), 0xFF3D5AFF.toInt(), 0xFF9A3DFF.toInt()),
        intArrayOf(0xFF12D6A3.toInt(), 0xFF0A84C6.toInt(), 0xFF1B2BB8.toInt()), intArrayOf(0xFFFFB020.toInt(), 0xFFFF4D3D.toInt(), 0xFF8E1FA8.toInt()),
        intArrayOf(0xFFB14DFF.toInt(), 0xFFFF4DA6.toInt(), 0xFF2A2FD0.toInt()), intArrayOf(0xFF7BE04A.toInt(), 0xFF0FA68A.toInt(), 0xFF0B4F8A.toInt()),
        intArrayOf(0xFFFF6A5B.toInt(), 0xFFD61F69.toInt(), 0xFF3A1C9E.toInt()), intArrayOf(0xFF4DE0FF.toInt(), 0xFF7A6BFF.toInt(), 0xFFFF5CAA.toInt()),
        intArrayOf(0xFFFFD23D.toInt(), 0xFF2FB56B.toInt(), 0xFF0E5C9C.toInt()), intArrayOf(0xFFFF7AC6.toInt(), 0xFF8C5BFF.toInt(), 0xFF1E88FF.toInt()),
    )

    private fun colors(title: String): IntArray = PALETTES[(title.hashCode() and 0x7FFFFFFF) % PALETTES.size]

    private fun key(g: Store.Game, portrait: Boolean) = g.file.path + if (portrait) "|portrait" else ""
    fun cached(g: Store.Game, portrait: Boolean = false): Bitmap? = cache.get(key(g, portrait))

    fun load(c: Context, g: Store.Game, portrait: Boolean = false, done: (Bitmap) -> Unit) {
        cached(g, portrait)?.let { done(it); return }
        val app = c.applicationContext
        val key = key(g, portrait)
        pool.execute {
            val cover = cache.get(key) ?: runCatching { found(app, g, portrait) }.getOrNull() ?: draw(app, g, if (portrait) TALL else SIZE, true)
            cache.put(key, cover)
            ui.post { done(cover) }
        }
    }

    /** A picture for the whole screen, and a version of it without any detail. */
    class Wide(val sharp: Bitmap, val soft: Bitmap)
    private val wides = LruCache<String, Wide>(8)

    /** The game's wide picture, else its cover, else the drawn design without the title. */
    fun wide(c: Context, g: Store.Game, done: (Wide) -> Unit) {
        val key = g.file.path
        wides.get(key)?.let { done(it); return }
        val app = c.applicationContext
        pool.execute {
            val w = wides.get(key) ?: run {
                val b = runCatching { Media.details(app, g).hero ?: found(app, g, false) }.getOrNull() ?: draw(app, g, SIZE, false)
                Wide(b, soften(b)).also { wides.put(key, it) }
            }
            ui.post { done(w) }
        }
    }

    /** The picture kept with a save, or null if it cannot be read. */
    fun shot(s: Save, done: (Bitmap?) -> Unit) {
        val key = "${s.file.path}|${s.time}"
        cache.get(key)?.let { done(it); return }
        pool.execute {
            val b = cache.get(key) ?: runCatching { BitmapFactory.decodeFile(s.picture!!.path) }.getOrNull()?.also { cache.put(key, it) }
            ui.post { done(b) }
        }
    }

    private fun soften(b: Bitmap): Bitmap {
        var soft = b
        while (soft.width > 24 && soft.height > 24) soft = Bitmap.createScaledBitmap(soft, soft.width / 2, soft.height / 2, true)
        while (soft.width < 200) soft = Bitmap.createScaledBitmap(soft, soft.width * 2, soft.height * 2, true)
        return soft
    }

    private fun found(c: Context, g: Store.Game, portrait: Boolean): Bitmap? {
        val file = (if (portrait) Media.portrait(c, g) else Media.square(c, g)) ?: return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        o.inSampleSize = max(1, min(o.outWidth, o.outHeight) / SIZE)
        o.inJustDecodeBounds = false
        val raw = BitmapFactory.decodeFile(file.path, o) ?: return null
        val h = if (portrait) TALL else SIZE
        val out = Bitmap.createBitmap(SIZE, h, Bitmap.Config.ARGB_8888)
        val c2 = Canvas(out)
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        fun fill(b: Bitmap) {
            val k = max(SIZE / b.width.toFloat(), h / b.height.toFloat())
            val w = b.width * k / 2; val t = b.height * k / 2
            c2.drawBitmap(b, null, RectF(SIZE / 2f - w, h / 2f - t, SIZE / 2f + w, h / 2f + t), p)
        }
        val shape = raw.width / raw.height.toFloat()
        if (!portrait || shape in 0.5f..0.8f) { fill(raw); return out }
        // Square or wide art keeps its shape, floating over a soft version of itself.
        fill(soften(raw))
        c2.drawColor(0x66000000)
        val w = SIZE * 0.88f; val t = w / shape
        val box = RectF((SIZE - w) / 2, (h - t) / 2, (SIZE + w) / 2, (h + t) / 2)
        c2.clipPath(Path().apply { addRoundRect(box, 26f, 26f, Path.Direction.CW) })
        c2.drawBitmap(raw, null, box, p)
        return out
    }

    /** The liveliest colour of a cover, lifted so it reads well on black. */
    fun accent(b: Bitmap): Int {
        val s = Bitmap.createScaledBitmap(b, 24, 24, true)
        val weight = FloatArray(12)
        val hue = FloatArray(12); val sat = FloatArray(12)
        val hsv = FloatArray(3)
        for (y in 0 until 24) for (x in 0 until 24) {
            Color.colorToHSV(s.getPixel(x, y), hsv)
            val w = hsv[1] * hsv[1] * hsv[2]
            val i = (hsv[0] / 30f).toInt().coerceIn(0, 11)
            weight[i] += w; hue[i] += hsv[0] * w; sat[i] += hsv[1] * w
        }
        val i = weight.indices.maxByOrNull { weight[it] } ?: return ACCENT
        if (weight[i] < 6f) return ACCENT  // a grey cover
        return Color.HSVToColor(floatArrayOf(hue[i] / weight[i], (sat[i] / weight[i]).coerceIn(0.4f, 0.62f), 1f))
    }

    /** The 32 by 32 icon every DS game carries in its banner. */
    private fun dsIcon(f: File): Bitmap? = runCatching {
        if (!f.extension.equals("nds", true)) return null
        RandomAccessFile(f, "r").use { r ->
            fun le(b: ByteArray, i: Int) = (b[i].toInt() and 255) or ((b[i + 1].toInt() and 255) shl 8)
            val head = ByteArray(4).also { r.seek(0x68); r.readFully(it) }
            val at = le(head, 0).toLong() or (le(head, 2).toLong() shl 16)
            if (at == 0L) return null
            val data = ByteArray(0x220).also { r.seek(at + 0x20); r.readFully(it) }
            val pal = IntArray(16) { i ->
                val v = le(data, 0x200 + i * 2)
                if (i == 0) 0 else Color.rgb((v and 31) * 255 / 31, (v shr 5 and 31) * 255 / 31, (v shr 10 and 31) * 255 / 31)
            }
            val px = IntArray(1024)
            for (i in 0 until 1024) {
                val b = data[i / 2].toInt()
                val tile = i / 64; val x = tile % 4 * 8 + i % 8; val y = tile / 4 * 8 + i % 64 / 8
                px[y * 32 + x] = pal[if (i % 2 == 0) b and 15 else b shr 4 and 15]
            }
            if (px.all { it == 0 }) null else Bitmap.createBitmap(px, 32, 32, Bitmap.Config.ARGB_8888)
        }
    }.getOrNull()

    private fun draw(ctx: Context, g: Store.Game, tall: Int, words: Boolean): Bitmap {
        val s = SIZE.toFloat(); val b = tall.toFloat()
        val out = Bitmap.createBitmap(SIZE, tall, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val k = colors(g.title)
        val rnd = Random(g.title.hashCode())
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        p.shader = LinearGradient(0f, 0f, s, b, intArrayOf(k[1], k[0], k[2]), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s, b, p)
        fun light(x: Float, y: Float, r: Float, color: Int) {
            p.shader = RadialGradient(x, y, r, color, color and 0xFFFFFF, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, s, b, p)
        }
        light(s * rnd.nextFloat(), s * 0.1f, s * 0.8f, k[0])
        light(s * 0.95f, b * (0.4f + 0.4f * rnd.nextFloat()), s * 0.7f, k[2])
        val cx = s * (0.62f + 0.2f * rnd.nextFloat()); val cy = b * (0.26f + 0.12f * rnd.nextFloat())
        when (g.system) {
            // Two panes, one behind the other: the console's two screens.
            Sys.NDS -> for (i in 0..1) {
                c.save(); c.rotate(-14f + rnd.nextInt(8), cx, cy); c.translate(-i * 60f, i * 96f)
                p.shader = LinearGradient(cx - 150, cy - 90, cx + 150, cy + 90, 0x8CFFFFFF.toInt(), 0x14FFFFFF, Shader.TileMode.CLAMP)
                c.drawRoundRect(cx - 150, cy - 90, cx + 150, cy + 90, 34f, 34f, p); c.restore()
            }
            // Record grooves.
            Sys.GBA -> { p.shader = null; p.style = Paint.Style.STROKE; p.strokeWidth = 13f
                for (i in 1..9) { p.color = Color.argb(150 - i * 14, 255, 255, 255); c.drawCircle(cx, cy, i * 36f, p) }
                p.style = Paint.Style.FILL }
            // Low-polygon crystal.
            Sys.N64 -> { p.shader = null
                val n = 7; val r = 200f; val turn = rnd.nextFloat() * 6f
                for (i in 0 until n) {
                    fun pt(j: Int): Pair<Float, Float> { val a = turn + j * 6.2832f / n; return cx + r * kotlin.math.cos(a) to cy + r * kotlin.math.sin(a) }
                    val (x1, y1) = pt(i); val (x2, y2) = pt(i + 1)
                    p.color = Color.argb(28 + (i * 53) % 130, 255, 255, 255)
                    c.drawPath(Path().apply { moveTo(cx - 34, cy + 26); lineTo(x1, y1); lineTo(x2, y2); close() }, p)
                } }
            // Towers of light.
            Sys.PS2 -> for (i in 0 until 11) {
                val h = b * (0.18f + 0.5f * rnd.nextFloat()); val x = i * s / 11
                p.shader = LinearGradient(0f, 0f, 0f, h, 0x73FFFFFF, 0x05FFFFFF, Shader.TileMode.CLAMP)
                c.drawRoundRect(x + 5, -20f, x + s / 11 - 5, h, 12f, 12f, p)
            }
            // Two halves that slide past each other.
            Sys.SWITCH, Sys.SWITCH2 -> for (i in 0..1) {
                val x = cx + if (i == 0) -158f else 14f; val y = cy + if (i == 0) -56f else 56f
                p.shader = LinearGradient(x, y - 190, x + 144, y + 190, if (i == 0) 0x8CFFFFFF.toInt() else 0x40FFFFFF, 0x14FFFFFF, Shader.TileMode.CLAMP)
                c.drawRoundRect(x, y - 190, x + 144, y + 190, 68f, 68f, p)
            }
            // Beams that cross behind a glowing core.
            Sys.XBOX, Sys.X360 -> {
                val turn = rnd.nextFloat() * 30f
                for (i in 0 until 4) {
                    c.save(); c.rotate(turn + i * 45f, cx, cy)
                    p.shader = LinearGradient(cx - 250, cy, cx + 250, cy, intArrayOf(0x00FFFFFF, 0x59FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
                    c.drawRoundRect(cx - 250, cy - 20, cx + 250, cy + 20, 20f, 20f, p); c.restore()
                }
                p.shader = null; p.color = 0x66FFFFFF
                c.drawCircle(cx, cy, if (g.system == Sys.XBOX) 74f else 96f, p)
            }
            // Slow waves.
            Sys.PS4 -> for (i in 0 until 5) {
                val y = b * (0.2f + i * 0.1f); val a = 40f + 40f * rnd.nextFloat()
                p.shader = LinearGradient(0f, y - a, 0f, y + 190, 0x4DFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
                c.drawPath(Path().apply { moveTo(0f, y); cubicTo(s * 0.3f, y - a * 2, s * 0.6f, y + a * 2, s.toFloat(), y - a); lineTo(s.toFloat(), y + 190); lineTo(0f, y + 190); close() }, p)
            }
        }
        if (!words) return out
        p.shader = LinearGradient(0f, b - s * 0.6f, 0f, b, 0x00000000, 0x8C000000.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s, b, p)
        p.shader = null
        val icon = if (g.system == Sys.NDS) dsIcon(g.file) else null
        if (icon != null) c.drawBitmap(icon, null, RectF(36f, 36f, 196f, 196f), Paint().apply { isFilterBitmap = false })
        val t = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = -1; typeface = Type.of(ctx, 800, true); letterSpacing = -0.03f }
        t.textSize = if (g.title.length > 26) 46f else if (g.title.length > 12) 56f else 70f
        val widest = g.title.split(' ').maxOf { t.measureText(it) }
        if (widest > SIZE - 72) t.textSize *= max(0.45f, (SIZE - 72) / widest * 0.98f)  // never split a word
        val text = StaticLayout.Builder.obtain(g.title, 0, g.title.length, t, SIZE - 72).setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END)
            .setLineSpacing(0f, 0.95f).setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED).setIncludePad(false).build()
        c.save(); c.translate(36f, b - 34 - text.height); text.draw(c); c.restore()
        return out
    }
}

/** Cover art with rounded corners, square unless [portrait]. */
class CoverView(c: Context, private val corner: Int, private val portrait: Boolean = false) : ImageView(c) {
    private var path: String? = null

    init {
        scaleType = ScaleType.CENTER_CROP
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, v.context.dp(corner).toFloat())
        }
        setBackgroundColor(0x1FFFFFFF)
    }

    fun show(g: Store.Game?) {
        path = g?.file?.path
        if (g == null) { setImageDrawable(null); return }
        if (Art.cached(g, portrait) == null) setImageDrawable(null)
        Art.load(context, g, portrait) { if (path == g.file.path) setImageBitmap(it) }
    }

    /** The moment of a save, or the cover if its picture cannot be read. */
    fun show(s: Save) {
        val me = s.file.path + s.time
        path = me
        setImageDrawable(null)
        Art.shot(s) { b -> if (path == me) { if (b != null) setImageBitmap(b) else show(s.game) } }
    }

    override fun onMeasure(w: Int, h: Int) {
        val exact = MeasureSpec.getMode(h) == MeasureSpec.EXACTLY
        super.onMeasure(w, if (exact) h else MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(w), MeasureSpec.EXACTLY))
    }
}

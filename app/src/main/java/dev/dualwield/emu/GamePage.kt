package dev.dualwield.emu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * What both lower screens share: a status line, portrait art with a reflection on the left, and logo, facts and details on
 * the right. Subclasses add their controls below the details. Nothing moves by itself, because the game needs the GPU.
 */
open class GamePage(c: Context) : FrameLayout(c) {
    /** Behind the glass on the page itself, and behind the sheets that cover the page. */
    protected val base = Backdrop(c)
    private val page = Backdrop(c)
    protected val column = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
    protected var accent = ACCENT
        private set
    protected var game: Store.Game? = null
        private set

    private val artW: Int
    private val artH: Int
    private val art: LinearLayout
    private val cover = CoverView(c, 22, portrait = true)
    private val mirror = ImageView(c)
    private val logo = ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER; visibility = GONE }
    private val title = c.label("", 25f, 800, lines = 2).apply { gravity = Gravity.CENTER }
    private val chips = LinearLayout(c).apply { gravity = Gravity.CENTER }
    private val maker = c.label("", 13f, 600)
    private val more = c.label("More", 13f, 600, ACCENT)
    private val about = c.label("", 13f, 400, 0xE0FFFFFF.toInt(), 3).apply { setLineSpacing(0f, 1.24f) }
    private val details: LiquidGlass
    private val system = c.label("", 12f, 600, INK_MUTED)
    private val speed = c.label("", 12f, 500, INK_MUTED)
    private val battery = Battery(c)
    private var found: GameDetails? = null
    private var sheet: View? = null
    private var reading: Runnable? = null
    private val ui = Handler(Looper.getMainLooper())

    init {
        setBackgroundColor(BG)
        val m = c.resources.displayMetrics
        artH = min(m.heightPixels - c.dp(88), (m.widthPixels * 0.4f / Art.PORTRAIT).toInt())
        artW = (artH * Art.PORTRAIT).toInt()
        cover.foreground = GradientDrawable().apply { cornerRadius = c.dp(22).toFloat(); setStroke(c.dp(1), 0x2EFFFFFF) }

        details = LiquidGlass(c, base, 22f).apply {
            isFocusable = false
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(15), c.dp(12), c.dp(15), c.dp(8))
                addView(LinearLayout(c).apply {
                    addView(maker, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(more, LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(8) })
                })
                addView(about, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = c.dp(7) })
            }, LayoutParams(-1, -1))
        }
        // As many whole lines as fit; the rest is behind "More".
        about.addOnLayoutChangeListener { v, _, t, _, b, _, _, _, _ ->
            val lines = ((b - t) / about.lineHeight).coerceAtLeast(1)
            if (lines != about.maxLines) v.post { about.maxLines = lines }
        }
        column.addView(FrameLayout(c).apply {
            addView(logo, LayoutParams(-1, -1))
            addView(title, LayoutParams(-1, -2, Gravity.CENTER))
        }, LinearLayout.LayoutParams(-1, c.dp(56)))
        column.addView(chips, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(8) })
        column.addView(details, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = c.dp(10) })

        art = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            addView(cover, LinearLayout.LayoutParams(artW, artH))
            addView(mirror, LinearLayout.LayoutParams(artW, c.dp(MIRROR)).apply { topMargin = c.dp(3) })
        }
        page.apply {
            setBackgroundColor(BG)
            clipChildren = false
            addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                clipChildren = false; clipToPadding = false
                setPadding(c.dp(20), c.dp(42), c.dp(20), 0)
                addView(art, LinearLayout.LayoutParams(-2, -2))
                addView(column, LinearLayout.LayoutParams(0, artH, 1f).apply { marginStart = c.dp(20) })
            }, LayoutParams(-1, -1))
        }
        addView(base, LayoutParams(-1, -1))
        addView(page, LayoutParams(-1, -1))
        // Outside the page, so a new number each second does not redraw the glass.
        addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(c.dp(22), 0, c.dp(22), 0)
            addView(system, LinearLayout.LayoutParams(0, -2, 1f))
            addView(speed)
            addView(battery, LinearLayout.LayoutParams(c.dp(23), c.dp(11)).apply { marginStart = c.dp(14) })
            addView(TextClock(c).apply {
                textSize = 12f; typeface = Type.of(c, 600); setTextColor(INK_MUTED); includeFontPadding = false
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(10) })
        }, LayoutParams(-1, c.dp(18)).apply { topMargin = c.dp(14) })
    }

    /** Shows a game; art and texts follow as soon as they are read from storage. */
    open fun show(g: Store.Game?) {
        val same = g != null && g.file == game?.file
        game = g
        battery.read()
        art.visibility = if (g == null) INVISIBLE else VISIBLE
        details.visibility = art.visibility
        if (same) return
        closeSheet(false)
        system.text = g?.system?.label ?: ""
        fill(null)
        cover.show(g)
        mirror.setImageDrawable(null)
        reading?.let(ui::removeCallbacks)
        if (g == null) return
        Art.load(context, g, portrait = true) {
            if (game?.file == g.file) {
                mirror.setImageBitmap(reflection(it))
                accent = Art.accent(it)
                tint(accent)
            }
        }
        val app = context.applicationContext
        // A short wait, so holding a direction in the library does not read every list on the way.
        reading = Runnable {
            reader.execute {
                val d = runCatching { Media.details(app, g) }.getOrNull()
                ui.post { if (game?.file == g.file) { fill(d); onDetails(d) } }
            }
        }.also { ui.postDelayed(it, 120) }
    }

    /** Colours taken from the art. */
    protected open fun tint(color: Int) { more.setTextColor(color) }
    protected open fun onDetails(d: GameDetails?) {}

    protected fun speed(text: String) { if (speed.text.toString() != text) speed.text = text }
    protected fun readBattery() = battery.read()

    fun bounce() {
        art.scaleX = 0.96f; art.scaleY = 0.96f
        art.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(OvershootInterpolator(1.6f)).start()
    }

    private fun fill(d: GameDetails?) {
        found = d
        val g = game
        val i = d?.info
        title.text = i?.title ?: g?.title ?: "DualWield"
        logo.setImageBitmap(d?.logo)
        logo.contentDescription = title.text
        logo.visibility = if (d?.logo != null) VISIBLE else GONE
        title.visibility = if (d?.logo != null) GONE else VISIBLE
        chips.removeAllViews()
        // Genre last: it is the longest and may be shortened.
        for (s in listOfNotNull(i?.year, i?.players?.let(::players), i?.genre)) chips.addView(context.label(s, 12f, 600, 0xE0FFFFFF.toInt()).apply {
            background = GradientDrawable().apply { cornerRadius = 99f * resources.displayMetrics.density; setColor(0x24FFFFFF) }
            setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
        }, LinearLayout.LayoutParams(-2, -2).apply { setMargins(context.dp(3), 0, context.dp(3), 0) })
        chips.visibility = if (chips.childCount > 0) VISIBLE else GONE
        maker.text = i?.developer ?: i?.publisher ?: "About"
        about.text = i?.about ?: if (d == null) "" else "No description on this device yet. Scrape this game in ES-DE and it shows up here."
        about.setTextColor(if (i?.about != null) 0xE0FFFFFF.toInt() else INK_MUTED)
        val open = i != null || d?.hero != null
        more.visibility = if (open) VISIBLE else GONE
        details.setOnClickListener(if (open) View.OnClickListener { openDetails() } else null)
        details.isClickable = open
        details.isFocusable = false
        details.contentDescription = if (open) "More about ${title.text}" else null
    }

    private fun players(s: String) = if (s == "1") "1 player" else "$s players"

    private fun openDetails() {
        val c = context
        val i = found?.info
        val g = game ?: return
        val body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        found?.hero?.let { h ->
            body.addView(ImageView(c).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(h)
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, c.dp(16).toFloat())
                }
            }, LinearLayout.LayoutParams(-1, c.dp(120)).apply { bottomMargin = c.dp(14) })
        }
        i?.about?.let { body.addView(c.label(it, 15f, 400, INK, Int.MAX_VALUE).apply { setLineSpacing(0f, 1.35f); setPadding(0, 0, 0, c.dp(10)) }) }
        for ((k, v) in listOf("System" to g.system.label, "Released" to i?.year, "Developer" to i?.developer, "Publisher" to i?.publisher,
            "Genre" to i?.genre, "Players" to i?.players, "File" to g.file.name)) {
            if (v == null) continue
            body.addView(View(c).apply { setBackgroundColor(0x1FFFFFFF) }, LinearLayout.LayoutParams(-1, 1))
            body.addView(LinearLayout(c).apply {
                setPadding(0, c.dp(10), 0, c.dp(10))
                addView(c.label(k, 14f, 400, INK_MUTED), LinearLayout.LayoutParams(c.dp(100), -2))
                addView(c.label(v, 14f, 600, INK, 3), LinearLayout.LayoutParams(0, -2, 1f))
            })
        }
        openSheet(title.text.toString(), body)
    }

    // ------------------------------------------------------------ sheets

    protected fun openSheet(name: String, body: View) {
        if (sheet != null) return
        val c = context
        val panel = LiquidGlass(c, page, 30f, dark = true).apply {
            isClickable = true
            isFocusable = false
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(20), c.dp(16), c.dp(16), c.dp(8))
                addView(LinearLayout(c).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(c.label(name, 23f, 800), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = c.dp(12) })
                    addView(c.pill("Done") { closeSheet() }.apply { isFocusable = false; isSelected = true })
                })
                addView(ScrollView(c).apply {
                    isVerticalScrollBarEnabled = false
                    isVerticalFadingEdgeEnabled = true
                    setFadingEdgeLength(c.dp(20))
                    isFocusable = false
                    addView(body)
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(8) })
            }, LayoutParams(-1, -2))
        }
        val scrim = FrameLayout(c).apply {
            setBackgroundColor(0x59000000)
            setOnClickListener { closeSheet() }
            isFocusable = false
            clipChildren = false
            addView(panel, LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(c.dp(12), c.dp(12), c.dp(12), c.dp(12)) })
        }
        sheet = scrim
        Feedback.give(Feedback.Kind.OPEN)
        addView(scrim, LayoutParams(-1, -1))
        scrim.alpha = 0f
        panel.translationY = c.dp(260).toFloat()
        scrim.animate().alpha(1f).setDuration(180).start()
        panel.animate().translationY(0f).setDuration(340).setInterpolator(DecelerateInterpolator(2.2f)).setUpdateListener { panel.invalidate() }.start()
    }

    protected open fun closeSheet(animate: Boolean = true) {
        val s = sheet ?: return
        sheet = null
        if (animate) Feedback.give(Feedback.Kind.BACK)
        if (animate) s.animate().alpha(0f).setDuration(160).withEndAction { removeView(s) }.start() else removeView(s)
    }

    // ------------------------------------------------------------ parts

    /** The lower edge of the art, upside down and fading out. Drawn once for each cover. */
    private fun reflection(b: Bitmap): Bitmap {
        val h = context.dp(MIRROR)
        val out = Bitmap.createBitmap(artW, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        p.shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply { setScale(artW / b.width.toFloat(), artH / b.height.toFloat()) })
        }
        val r = context.dp(22).toFloat()
        c.save()
        c.translate(0f, artH.toFloat())
        c.scale(1f, -1f)
        c.drawRoundRect(0f, 0f, artW.toFloat(), artH.toFloat(), r, r, p)
        c.restore()
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0x57000000, 0, Shader.TileMode.CLAMP)
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        c.drawRect(0f, 0f, artW.toFloat(), h.toFloat(), p)
        return out
    }

    private class Battery(c: Context) : View(c) {
        private var level = -1
        private val d = resources.displayMetrics.density
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d; color = 0x80FFFFFF.toInt() }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()

        fun read() {
            val v = context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            visibility = if (v in 1..100) VISIBLE else GONE
            contentDescription = "Battery $v percent"
            if (v != level) { level = v; invalidate() }
        }

        override fun onDraw(c: Canvas) {
            val body = width - 3 * d
            r.set(d / 2, d / 2, body, height - d / 2)
            c.drawRoundRect(r, 3.5f * d, 3.5f * d, line)
            fill.color = if (level <= 15) 0xFFFF453A.toInt() else INK_MUTED
            r.set(2 * d, 2 * d, 2 * d + (body - 3.5f * d) * level.coerceIn(0, 100) / 100f, height - 2 * d)
            c.drawRoundRect(r, 2 * d, 2 * d, fill)
            fill.color = 0x80FFFFFF.toInt()
            c.drawRoundRect(width - 2 * d, height * 0.34f, width.toFloat(), height * 0.66f, d, d, fill)
        }
    }

    private companion object {
        const val MIRROR = 34
        val reader = Executors.newSingleThreadExecutor()
    }
}

/** Five stars with a caption. Read-only without [onPick]. */
class Stars(c: Context) : View(c) {
    var onPick: ((Float) -> Unit)? = null
    private var value = 0f
    private var caption = ""
    // The path is drawn enlarged, so the rounding is in units of the star's radius.
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x38FFFFFF; pathEffect = CornerPathEffect(0.16f) }
    private val full = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT; pathEffect = CornerPathEffect(0.16f) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK_MUTED; textAlign = Paint.Align.CENTER; typeface = Type.of(c, 500); textSize = 11 * resources.displayMetrics.scaledDensity
    }
    private val star = Path().apply {
        for (i in 0 until 10) {
            val a = -Math.PI / 2 + i * Math.PI / 5
            val r = if (i % 2 == 0) 1.0 else 0.48
            val x = (r * cos(a)).toFloat(); val y = (r * sin(a)).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

    fun tint(color: Int) { full.color = color; invalidate() }

    fun show(v: Float, mine: Boolean) {
        value = v
        caption = if (mine) "Your rating" else if (v > 0) "%.1f of 5".format(v) else if (onPick != null) "Tap to rate" else "Not rated"
        contentDescription = if (v == 0f) caption else "%.1f of 5 stars".format(v) + if (mine) ", your rating" else ""
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val step = width / 5f
        val r = min(step * 0.44f, height * 0.25f)
        for (i in 0 until 5) {
            val s = c.save()
            c.translate(step * (i + 0.5f), height * 0.34f)
            c.scale(r, r)
            c.drawPath(star, empty)
            val part = (value - i).coerceIn(0f, 1f)
            if (part > 0) { c.clipRect(-1f, -1.1f, -1f + 2 * part, 1.1f); c.drawPath(star, full) }
            c.restoreToCount(s)
        }
        c.drawText(caption, width / 2f, height - text.descent(), text)
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val pick = onPick ?: return false
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val v = (e.x / width * 5).toInt().coerceIn(0, 4) + 1f
            Feedback.give(Feedback.Kind.TAP)
            show(v, true)
            pick(v)
        }
        return true
    }
}

/** Seconds played for each game. Only the game process writes; the library reads. */
@Suppress("DEPRECATION")
object PlayTime {
    private fun prefs(c: Context) = c.getSharedPreferences("playtime", Context.MODE_MULTI_PROCESS)
    fun seconds(c: Context, g: Store.Game): Long = prefs(c).getLong(g.file.path, 0L)
    fun set(c: Context, g: Store.Game, s: Long) { prefs(c).edit().putLong(g.file.path, s).commit() }

    fun text(s: Long): String = when {
        s < 60 -> "New"
        s < 3600 -> "${s / 60} min"
        else -> "${s / 3600} h ${s % 3600 / 60} min"
    }
}

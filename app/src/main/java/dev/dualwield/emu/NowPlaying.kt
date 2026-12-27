package dev.dualwield.emu

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The lower screen while a one-screen game runs: portrait art on the left; logo, details, saves and rating on the right.
 * Everything is touch only. The Saves button opens a glass sheet with the save slots.
 */
class NowPlaying(c: Context, private val game: Store.Game, private val actions: Actions) : FrameLayout(c) {
    interface Actions {
        fun stateFile(slot: Int): File
        fun save(slot: Int)
        fun load(slot: Int)
        fun menu()
        fun fast()
        fun swap()
    }

    private val base = Backdrop(c)
    private val page = Backdrop(c)
    private val logo = ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true; visibility = GONE }
    private val title = c.label(game.title, 26f, 800, lines = 3).apply { gravity = Gravity.CENTER }
    private val facts = c.label(game.system.label, 13f, 600, INK_MUTED, 4).apply { setLineSpacing(0f, 1.25f) }
    private val about = c.label("", 14f, 400, INK, Int.MAX_VALUE).apply { setLineSpacing(0f, 1.32f) }
    private val stars = Stars(c)
    private val status = c.label("", 12f, 500, INK_MUTED)
    private val fastButton: View
    private var sheet: View? = null
    private var slots: LinearLayout? = null

    init {
        setBackgroundColor(BG)
        val m = c.resources.displayMetrics
        val artW = min(m.widthPixels * 0.37f, m.heightPixels * 0.86f * Art.PORTRAIT).toInt()
        val cover = CoverView(c, 22, portrait = true).apply { show(game) }
        val details = LiquidGlass(c, base, 24f).apply {
            addView(ScrollView(c).apply {
                isVerticalScrollBarEnabled = false
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(c.dp(28))
                overScrollMode = OVER_SCROLL_NEVER
                isFocusable = false
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(c.dp(16), c.dp(15), c.dp(16), c.dp(15))
                    addView(facts)
                    addView(about, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(9) })
                })
            }, LayoutParams(-1, -1))
        }
        fastButton = c.glassButton(base, "fast", "Fast forward", 46) { actions.fast() }
        val right = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            addView(FrameLayout(c).apply {
                addView(logo, LayoutParams(-1, -1, Gravity.CENTER))
                addView(title, LayoutParams(-1, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, 0, 1.05f))
            addView(details, LinearLayout.LayoutParams(-1, 0, 2.5f).apply { topMargin = c.dp(12) })
            addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                addView(LiquidGlass(c, base).apply {
                    contentDescription = "Saves"
                    addView(LinearLayout(c).apply {
                        gravity = Gravity.CENTER
                        addView(ImageView(c).apply { setImageDrawable(IconDrawable("save", ACCENT)) }, LinearLayout.LayoutParams(c.dp(18), c.dp(18)))
                        addView(c.label("Saves", 15f, 600).apply { setPadding(c.dp(8), 0, 0, 0) })
                    }, LayoutParams(-2, -2, Gravity.CENTER))
                    setOnClickListener { openSaves() }
                    isFocusable = false
                }, LinearLayout.LayoutParams(0, c.dp(46), 1f))
                addView(stars, LinearLayout.LayoutParams(0, c.dp(46), 1.15f).apply { marginStart = c.dp(12) })
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(12) })
            addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                addView(status, LinearLayout.LayoutParams(0, -2, 1f))
                for (b in listOf(fastButton, c.glassButton(base, "swap", "Swap screens", 46) { actions.swap() },
                    c.glassButton(base, "pause", "Menu", 46, solid = true) { actions.menu() }))
                    addView(b, LinearLayout.LayoutParams(c.dp(46), c.dp(46)).apply { marginStart = c.dp(10) })
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(12) })
        }
        page.apply {
            setBackgroundColor(BG)
            clipChildren = false
            addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER
                clipChildren = false
                setPadding(c.dp(22), c.dp(18), c.dp(22), c.dp(18))
                val artH = (artW / Art.PORTRAIT).toInt()
                addView(cover, LinearLayout.LayoutParams(artW, artH))
                addView(right, LinearLayout.LayoutParams(0, artH, 1f).apply { marginStart = c.dp(22) })
            }, LayoutParams(-1, -1))
        }
        addView(base, LayoutParams(-1, -1))
        addView(page, LayoutParams(-1, -1))

        val mine = Store.ratings(c).getFloat(game.file.path, 0f)
        stars.show(mine, mine > 0)
        stars.onPick = { Store.ratings(c).edit().putFloat(game.file.path, it).apply() }
        val app = c.applicationContext
        val ui = Handler(Looper.getMainLooper())
        thread {
            val info = Media.info(app, game)
            val picture = Media.logo(app, game)?.let { f -> runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull() }
            ui.post {
                if (picture != null) { logo.setImageBitmap(picture); logo.visibility = VISIBLE; title.visibility = GONE; logo.contentDescription = game.title }
                fill(info)
                if (mine == 0f && info?.rating != null) stars.show(info.rating, false)
            }
        }
    }

    private fun fill(i: GameInfo?) {
        i?.title?.let { title.text = it }
        val by = listOfNotNull(i?.developer, i?.publisher).distinct().joinToString(" / ")
        facts.text = listOf(listOfNotNull(game.system.label, i?.year).joinToString("  ·  "), by,
            listOfNotNull(i?.genre, i?.players?.let { if (it == "1") "1 player" else "$it players" }).joinToString("  ·  "))
            .filter { it.isNotEmpty() }.joinToString("\n")
        about.text = i?.about ?: "No description for this game on your device yet. Scrape it in ES-DE and it will show up here."
        if (i?.about == null) about.setTextColor(INK_MUTED)
    }

    fun refresh(fast: Boolean) { fastButton.isSelected = fast; fillSlots() }
    fun fps(v: Float) { status.text = "%.0f fps".format(v) }

    // ------------------------------------------------------------ saves

    private fun openSaves() {
        if (sheet != null) return
        val c = context
        val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        slots = list
        val panel = LiquidGlass(c, page, 32f, dark = true).apply {
            isClickable = true
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(20), c.dp(16), c.dp(16), c.dp(12))
                addView(LinearLayout(c).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(c.label("Saves", 24f, 800), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(c.pill("Done") { closeSaves() }.apply { isFocusable = false; isSelected = true })
                })
                addView(ScrollView(c).apply { isVerticalScrollBarEnabled = false; isFocusable = false; addView(list) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(6) })
            }, LayoutParams(-1, -2))
        }
        val scrim = FrameLayout(c).apply {
            setBackgroundColor(0x59000000)
            setOnClickListener { closeSaves() }
            isFocusable = false
            clipChildren = false
            addView(panel, LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(c.dp(14), c.dp(14), c.dp(14), c.dp(14)) })
        }
        sheet = scrim
        fillSlots()
        addView(scrim, LayoutParams(-1, -1))
        scrim.alpha = 0f
        panel.translationY = c.dp(260).toFloat()
        scrim.animate().alpha(1f).setDuration(180).start()
        panel.animate().translationY(0f).setDuration(340).setInterpolator(DecelerateInterpolator(2.2f)).setUpdateListener { panel.invalidate() }.start()
    }

    private fun closeSaves() {
        val s = sheet ?: return
        sheet = null
        slots = null
        s.animate().alpha(0f).setDuration(160).withEndAction { removeView(s) }.start()
    }

    private fun fillSlots() {
        val list = slots ?: return
        val c = context
        list.removeAllViews()
        for (n in 1..5) {
            val f = actions.stateFile(n)
            val used = f.isFile
            list.addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(c.label("Slot $n", 16f, 600))
                    addView(c.label(if (used) DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(f.lastModified())) else "Empty",
                        13f, 400, INK_MUTED).apply { setPadding(0, c.dp(4), 0, 0) })
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (used) addView(c.pill("Load") { actions.load(n); closeSaves() }.apply { isFocusable = false })
                addView(c.pill("Save") { actions.save(n) }.apply { isFocusable = false })
            }, LinearLayout.LayoutParams(-1, c.dp(56)))
        }
    }

    /** Five stars. Shows the scraped rating until the user taps their own. */
    private class Stars(c: Context) : View(c) {
        var onPick: (Float) -> Unit = {}
        private var value = 0f
        private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x38FFFFFF }
        private val full = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
        private val star = Path().apply {
            for (i in 0 until 10) {
                val a = -Math.PI / 2 + i * Math.PI / 5
                val r = if (i % 2 == 0) 1.0 else 0.44
                val x = (r * cos(a)).toFloat(); val y = (r * sin(a)).toFloat()
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }

        fun show(v: Float, mine: Boolean) {
            value = v
            contentDescription = if (v == 0f) "Not rated" else "%.1f of 5 stars".format(v) + if (mine) ", your rating" else ""
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            val step = width / 5f
            val r = min(step * 0.42f, height * 0.26f)
            for (i in 0 until 5) {
                val s = c.save()
                c.translate(step * (i + 0.5f), height / 2f)
                c.scale(r, r)
                c.drawPath(star, empty)
                val part = (value - i).coerceIn(0f, 1f)
                if (part > 0) { c.clipRect(-1f, -1.1f, -1f + 2 * part, 1.1f); c.drawPath(star, full) }
                c.restoreToCount(s)
            }
        }

        @Suppress("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                val v = (e.x / width * 5).toInt().coerceIn(0, 4) + 1f
                show(v, true)
                onPick(v)
            }
            return true
        }
    }
}

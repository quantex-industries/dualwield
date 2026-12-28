package dev.dualwield.emu

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One saved moment of a game. */
class Save(val game: Store.Game, val slot: Int, val file: File) {
    val time = file.lastModified()
    val age get() = DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
    val label get() = "Slot $slot · $age"
    /** Null if there is none, or if it is left from an older save in this slot. */
    val picture: File? = Saves.picture(file).takeIf { it.isFile && abs(it.lastModified() - time) < 20_000 }
}

object Saves {
    const val SLOTS = 5
    fun file(g: Store.Game, slot: Int) = File(Store.states(g.system), "${g.file.nameWithoutExtension}.state$slot")
    fun picture(state: File) = File(state.path + ".jpg")

    /** Every save of these games. Reads each folder only once. */
    fun all(games: List<Store.Game>): Map<File, List<Save>> {
        val names = games.map { it.system }.distinct().associateWith { Store.states(it).list()?.toHashSet() ?: hashSetOf<String>() }
        return games.filter { g -> val n = names[g.system]!!; n.isNotEmpty() && (1..SLOTS).any { "${g.file.nameWithoutExtension}.state$it" in n } }.associate { it.file to of(it) }
    }

    /** Newest first. */
    fun of(g: Store.Game): List<Save> = if (g.system.isSwitch) emptyList()
        else (1..SLOTS).map { it to file(g, it) }.filter { it.second.isFile }.map { Save(g, it.first, it.second) }.sortedByDescending { it.time }
}

/** What both kinds of library tell the main screen. */
interface LibraryHost {
    fun chosen(g: Store.Game)
    fun play(g: Store.Game, slot: Int = 0)
    /** Play and the saves of a game in a popup. */
    fun menu(g: Store.Game)
    fun shuffle()
}

/** One line of the library: games, or saves. */
class Shelf(val title: String?, val games: List<Store.Game>, val saves: List<Save> = emptyList(), val grid: Boolean = false)

/** The view that fills the main screen: [TvLibrary] or [GameFlow]. */
interface LibraryView {
    /** [fresh]: other games than before, so begin at the top. */
    fun show(shelves: List<Shelf>, games: List<Store.Game>, saves: Map<File, List<Save>>, fresh: Boolean)
    /** Makes a game the chosen one without starting it. */
    fun pick(g: Store.Game)
    /** What the dock and the system bars cover. */
    fun room(r: Rect)
}

/** The artwork of a game across the whole screen, fading to black below. A new picture fades in over the old one. */
@SuppressLint("ViewConstructor")
class HeroView(c: Context, private val ambient: Boolean) : View(c) {
    private var now: Art.Wide? = null
    private var before: Art.Wide? = null
    private var k = 1f
    private var fade: ValueAnimator? = null
    private var path: String? = null
    private val ui = Handler(Looper.getMainLooper())
    private var waiting: Runnable? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val mask = Paint().apply { blendMode = BlendMode.DST_IN }
    private val shade = Paint(Paint.DITHER_FLAG)
    private val side = Paint(Paint.DITHER_FLAG)
    private val box = RectF()

    fun show(g: Store.Game?) {
        if (path == g?.file?.path) return
        path = g?.file?.path
        waiting?.let(ui::removeCallbacks)
        if (g == null) { now = null; before = null; invalidate(); return }
        // A short wait, so holding a direction does not read every picture on the way.
        waiting = Runnable { Art.wide(context, g) { if (path == g.file.path) turn(it) } }.also { ui.postDelayed(it, if (now == null) 0 else 140) }
    }

    private fun turn(w: Art.Wide) {
        if (w === now) return
        fade?.cancel()
        before = now; now = w
        if (before == null || !ValueAnimator.areAnimatorsEnabled()) { before = null; k = 1f; invalidate(); return }
        fade = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380
            addUpdateListener { k = it.animatedValue as Float; if (k >= 1f) before = null; invalidate() }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val f = h.toFloat()
        shade.shader = if (ambient) LinearGradient(0f, 0f, 0f, f, intArrayOf(0xB3000000.toInt(), 0x80000000.toInt(), 0xF2000000.toInt()), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            else LinearGradient(0f, 0f, 0f, f, intArrayOf(0x66000000, 0x0D000000, 0x59000000, 0xE6000000.toInt(), BG), floatArrayOf(0f, 0.18f, 0.5f, 0.8f, 1f), Shader.TileMode.CLAMP)
        side.shader = LinearGradient(0f, 0f, w * 0.62f, 0f, 0xBF000000.toInt(), 0, Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(BG)
        before?.let { draw(c, it, 1f) }
        now?.let { draw(c, it, k) }
        val w = width.toFloat(); val h = height.toFloat()
        if (!ambient && width > height) c.drawRect(0f, 0f, w, h, side)
        c.drawRect(0f, 0f, w, h, shade)
    }

    private fun fill(c: Canvas, b: Bitmap, w: Float, h: Float) {
        val s = max(w / b.width, h / b.height)
        box.set((w - b.width * s) / 2, 0f, (w + b.width * s) / 2, b.height * s)
        // The middle of a soft picture, but the upper part of a sharp one, where faces are.
        box.offset(0f, (h - b.height * s) * 0.3f)
        c.drawBitmap(b, null, box, paint)
    }

    private fun draw(c: Canvas, p: Art.Wide, a: Float) {
        val w = width.toFloat(); val h = height.toFloat()
        val layer = c.saveLayerAlpha(0f, 0f, w, h, (a * 255).toInt())
        fill(c, p.soft, w, h)
        val b = p.sharp
        if (!ambient) {
            val shape = b.width / b.height.toFloat()
            if (w > h && shape < 1.25f) {
                // Beside the text, and fading into the soft picture.
                val s = c.saveLayer(0f, 0f, w, h, null)
                val tall = max(h, 1f); val wide = min(tall * shape, w * 0.6f)
                val z = max(wide / b.width, tall / b.height)
                c.clipRect(w - wide, 0f, w, h)
                box.set(w - wide / 2 - b.width * z / 2, (h - b.height * z) / 2, w - wide / 2 + b.width * z / 2, (h + b.height * z) / 2)
                c.drawBitmap(b, null, box, paint)
                mask.shader = LinearGradient(w - wide, 0f, w - wide * 0.45f, 0f, 0, BG, Shader.TileMode.CLAMP)
                c.drawRect(0f, 0f, w, h, mask)
                c.restoreToCount(s)
            } else fill(c, b, w, h)
        }
        c.restoreToCount(layer)
    }

    override fun onDetachedFromWindow() { fade?.cancel(); waiting?.let(ui::removeCallbacks); super.onDetachedFromWindow() }
}

/** A cover or the picture of a save, with a title below. The chosen one lifts forward. */
@SuppressLint("ViewConstructor")
private class Tile(c: Context, private val lib: TvLibrary) : FrameLayout(c) {
    private val cover = CoverView(c, 14)
    private val name = c.label("", 13f, 600)
    private val note = c.label("", 12f, 400, INK_MUTED)
    private val ring = GradientDrawable().apply { cornerRadius = c.dp(14).toFloat(); setStroke(c.dp(3), INK) }
    private var on = false
    var game: Store.Game? = null
        private set
    private var save: Save? = null

    init {
        clipChildren = false
        isFocusable = false
        addView(cover)
        addView(name)
        addView(note)
        setOnClickListener { val g = game ?: return@setOnClickListener; lib.touched(g, save) }
        setOnLongClickListener { game?.let(lib.host::menu); true }
    }

    fun bind(g: Store.Game, s: Save?, w: Int, h: Int) {
        game = g; save = s
        cover.layoutParams = LayoutParams(w, h)
        name.layoutParams = LayoutParams(w - context.dp(4), -2).apply { topMargin = h + context.dp(10); leftMargin = context.dp(2) }
        note.layoutParams = LayoutParams(w - context.dp(4), -2).apply { topMargin = h + context.dp(29); leftMargin = context.dp(2) }
        name.text = g.title
        note.text = s?.label ?: g.system.label
        contentDescription = if (s == null) "${g.title}, ${g.system.label}" else "${g.title}, continue from ${s.label}"
        if (s?.picture != null) cover.show(s) else cover.show(g)
        mark(false, now = true)
    }

    fun mark(to: Boolean, now: Boolean = false) {
        if (to == on && !now) return
        on = to
        cover.foreground = if (to) ring else null
        translationZ = if (to) 1f else 0f
        val k = if (to) 1.08f else 1f
        animate().cancel()
        if (now) { scaleX = k; scaleY = k }
        else animate().scaleX(k).scaleY(k).setDuration(220).setInterpolator(OvershootInterpolator(if (to) 1.8f else 0f)).start()
    }
}

/** A row of tiles that scrolls sideways. Only tiles on the screen exist. */
@SuppressLint("ViewConstructor")
private class Strip(c: Context, private val lib: TvLibrary, val shelf: Shelf, private val pad: Int, private val gap: Int, private val tileW: Int, private val tileH: Int) : FrameLayout(c) {
    val size = if (shelf.saves.isNotEmpty()) shelf.saves.size else shelf.games.size
    private val above = c.dp(if (shelf.title != null) 46 else 8)
    val high = above + tileH + c.dp(if (shelf.grid) 58 else 62)
    private val made = HashMap<Int, Tile>()
    private val spare = ArrayDeque<Tile>()
    private val area = FrameLayout(c).apply { clipChildren = false; minimumWidth = 2 * pad + size * (tileW + gap) - gap }
    private var live = false
    private var marked = -1
    var at = 0

    private val scroller = object : HorizontalScrollView(c) {
        override fun onScrollChanged(l: Int, t: Int, ol: Int, ot: Int) { super.onScrollChanged(l, t, ol, ot); populate() }
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); post { populate() } }
    }.apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        clipChildren = false
        isFocusable = false
        addView(area, LayoutParams(-2, -1))
    }

    init {
        clipChildren = false
        if (shelf.title != null) addView(c.label(shelf.title, 21f, 750).apply { isAccessibilityHeading = true },
            LayoutParams(-2, -2).apply { leftMargin = pad; topMargin = c.dp(12) })
        addView(scroller, LayoutParams(-1, high - above).apply { topMargin = above })
    }

    fun game(i: Int) = if (shelf.saves.isNotEmpty()) shelf.saves[i].game else shelf.games[i]
    fun save(i: Int) = shelf.saves.getOrNull(i)

    fun live(on: Boolean) { if (live != on) { live = on; populate() } }

    private fun populate() {
        val w = scroller.width
        val pitch = tileW + gap
        val from = if (!live || w == 0) 0 else max(0, (scroller.scrollX - pad) / pitch - 1)
        val to = if (!live || w == 0) -1 else min(size - 1, (scroller.scrollX + w - pad) / pitch + 1)
        val gone = made.keys.filter { it !in from..to }
        for (i in gone) made.remove(i)!!.let { it.visibility = INVISIBLE; spare += it }
        for (i in from..to) if (i !in made) {
            val t = spare.removeLastOrNull() ?: Tile(context, lib).also(area::addView)
            t.layoutParams = LayoutParams(tileW, -1).apply { leftMargin = pad + i * pitch }
            t.bind(game(i), save(i), tileW, tileH)
            t.visibility = VISIBLE
            if (i == marked) t.mark(true, now = true)
            made[i] = t
        }
    }

    /** Shows the focus on tile [i], or on none. */
    fun mark(i: Int) {
        if (i == marked) return
        made[marked]?.mark(false)
        marked = i
        if (i < 0) return
        at = i
        made[i]?.mark(true)
        val x = i * (tileW + gap)
        if (!shelf.grid) scroller.smoothScrollTo(x, 0)
    }
}

/**
 * The library in the manner of a TV: the chosen game large on top with its buttons, and shelves below. It has one focus
 * of its own for the controller: a row, and a place in that row. Row 0 is the buttons.
 */
@SuppressLint("ViewConstructor")
class TvLibrary(c: Context, val host: LibraryHost) : FrameLayout(c), LibraryView {
    private val base = Backdrop(c)
    private val hero = HeroView(c, false)
    private val strips = ArrayList<Strip>()
    private val column = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
    private val top = LinearLayout(c)
    private val logo = ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER; visibility = GONE; adjustViewBounds = true }
    private val title = c.label("", 36f, 800, lines = 2)
    private val meta = c.label("", 14f, 500, 0xD9FFFFFF.toInt(), 2)
    private val playPill = GlassPill(c, base, "play", "Play", solid = true) { game?.let { host.play(it) } }
    private val savesPill = GlassPill(c, base, "save", "Saves") { game?.let(host::menu) }
    private val mix = c.glassButton(base, "shuffle", "Surprise me", 48) { host.shuffle() } as LiquidGlass
    private var shelves = listOf<Shelf>()
    private var games = listOf<Store.Game>()
    private var saves = mapOf<File, List<Save>>()
    private var game: Store.Game? = null
    private var row = 0
    private var button = 0
    private var ring = false
    private var armed = false
    private val covered = Rect()
    private val ui = Handler(Looper.getMainLooper())
    private var reading: Runnable? = null
    private val veil = Paint(Paint.DITHER_FLAG)
    private val scroll = object : ScrollView(c) {
        override fun onScrollChanged(l: Int, t: Int, ol: Int, ot: Int) { super.onScrollChanged(l, t, ol, ot); moved() }
    }.apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        clipChildren = false; clipToPadding = false
        isFocusable = false
        addView(column, LayoutParams(-1, -2))
    }

    init {
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        clipChildren = false
        base.addView(hero)
        addView(base, LayoutParams(-1, -1))
        addView(scroll, LayoutParams(-1, -1))
        logo.maxHeight = c.dp(96); logo.maxWidth = c.dp(300)
        top.apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false; clipToPadding = false
            addView(logo, LinearLayout.LayoutParams(-2, -2))
            addView(title, LinearLayout.LayoutParams(-2, -2))
            addView(meta, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(10) })
            addView(LinearLayout(c).apply {
                clipChildren = false; clipToPadding = false
                gravity = Gravity.CENTER_VERTICAL
                addView(playPill, LinearLayout.LayoutParams(c.dp(132), c.dp(48)))
                addView(savesPill, LinearLayout.LayoutParams(c.dp(132), c.dp(48)).apply { marginStart = c.dp(10) })
                addView(mix, LinearLayout.LayoutParams(c.dp(48), c.dp(48)).apply { marginStart = c.dp(10) })
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(16) })
        }
    }

    private val wide get() = width > height
    private fun buttons() = listOf(playPill, savesPill, mix).filter { it.visibility == VISIBLE }

    override fun room(r: Rect) { if (covered != r) { covered.set(r); requestLayout(); post(::build) } }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        post(::build)
    }

    override fun show(shelves: List<Shelf>, games: List<Store.Game>, saves: Map<File, List<Save>>, fresh: Boolean) {
        this.shelves = shelves; this.games = games; this.saves = saves
        if (fresh) { row = 0; button = 0; scroll.scrollTo(0, 0) }
        build()
        val g = game
        if (g == null || games.none { it.file == g.file }) { game = null; games.firstOrNull()?.let(::pick) ?: hero.show(null) } else tell()
    }

    /** Lays out all rows. Cheap, because tiles are made only for what can be seen. */
    private fun build() {
        if (width == 0) return
        val c = context
        val y = scroll.scrollY
        hero.layoutParams = LayoutParams(-1, (height * if (wide) 1f else 0.72f).toInt())
        for (s in strips) column.removeView(s)
        strips.clear()
        if (top.parent == null) column.addView(top)
        val pad = c.dp(if (wide) 44 else 24)
        val gap = c.dp(if (wide) 18 else 14)
        val inner = width - 2 * pad - covered.left - covered.right
        top.gravity = Gravity.BOTTOM or if (wide) Gravity.START else Gravity.CENTER_HORIZONTAL
        for (t in listOf(title, meta)) t.gravity = if (wide) Gravity.START else Gravity.CENTER
        title.maxWidth = if (wide) (width * 0.52f).toInt() else width - 2 * pad
        meta.maxWidth = title.maxWidth
        top.setPadding(pad, 0, pad, c.dp(if (wide) 10 else 14))
        scroll.setPadding(covered.left, 0, covered.right, covered.bottom + c.dp(16))
        val shelfW = c.dp(if (wide) 124 else 128)
        val saveW = c.dp(if (wide) 172 else 204)
        for (s in shelves) {
            if (!s.grid) {
                val w = if (s.saves.isEmpty()) shelfW else saveW
                strips += Strip(c, this, s, pad, gap, w, if (s.saves.isEmpty()) w else w * 9 / 16)
                continue
            }
            val n = max(2, (inner + gap) / (c.dp(if (wide) 122 else 104) + gap))
            val w = (inner - (n - 1) * gap) / n
            s.games.chunked(n).forEachIndexed { i, part -> strips += Strip(c, this, Shelf(if (i == 0) s.title else null, part, grid = true), pad, gap, w, w) }
        }
        // Lying down, the pictures of the first shelf stay above the bar, as long as the title has room.
        val first = strips.firstOrNull()?.high ?: 0
        top.layoutParams = LinearLayout.LayoutParams(-1, if (wide) (height - covered.bottom - first).coerceIn(covered.top + c.dp(166), max(covered.top + c.dp(166), height * 6 / 10)) else height * 56 / 100)
        for (s in strips) column.addView(s, LinearLayout.LayoutParams(-1, s.high))
        row = min(row, strips.size)
        val h = covered.top * 1.5f + c.dp(10)
        veil.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(0xE6000000.toInt(), 0x99000000.toInt(), 0), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        post { scroll.scrollTo(0, y); moved(); mark() }
    }

    private fun moved() {
        val y = scroll.scrollY
        hero.translationY = -y * 0.45f
        hero.alpha = (1 - y / (height * 0.75f)).coerceIn(0.12f, 1f)
        for (s in strips) s.live(s.bottom > y - height / 2 && s.top < y + height * 3 / 2)
        for (b in buttons()) b.invalidate()
        invalidate()
    }

    /** Keeps the clock readable while covers scroll below it. */
    override fun dispatchDraw(c: Canvas) {
        super.dispatchDraw(c)
        if (covered.top == 0) return
        veil.alpha = min(255, scroll.scrollY)
        c.drawRect(0f, 0f, width.toFloat(), covered.top * 1.5f + context.dp(10), veil)
    }

    // ------------------------------------------------------------ the chosen game

    override fun pick(g: Store.Game) {
        if (game?.file == g.file) return
        game = g
        hero.show(g)
        tell()
        host.chosen(g)
    }

    private fun tell() {
        val g = game ?: return
        val n = saves[g.file].orEmpty().size
        savesPill.visibility = if (n > 0) VISIBLE else GONE
        savesPill.label.text = "Saves · $n"
        button = min(button, buttons().size - 1)
        details(g, null)
        reading?.let(ui::removeCallbacks)
        val app = context.applicationContext
        reading = Runnable { reader.execute {
            val d = runCatching { Media.details(app, g) }.getOrNull()
            ui.post { if (game?.file == g.file) details(g, d) }
        } }.also { ui.postDelayed(it, 120) }
        mark()
    }

    private fun details(g: Store.Game, d: GameDetails?) {
        title.text = d?.info?.title ?: g.title
        logo.setImageBitmap(d?.logo)
        logo.contentDescription = title.text
        logo.visibility = if (d?.logo != null) VISIBLE else GONE
        title.visibility = if (d?.logo != null) GONE else VISIBLE
        val s = PlayTime.seconds(context, g)
        meta.text = listOfNotNull(g.system.label, d?.info?.year, d?.info?.genre, if (s >= 60) "${PlayTime.text(s)} played" else null).joinToString("  ·  ")
    }

    fun touched(g: Store.Game, s: Save?) { pick(g); host.play(g, s?.slot ?: 0) }

    // ------------------------------------------------------------ controller

    private fun mark() {
        val on = ring && isFocused
        val b = buttons()
        for (v in listOf(playPill, savesPill, mix)) v.ringed = on && row == 0 && v === b.getOrNull(button)
        strips.forEachIndexed { i, s -> s.mark(if (on && row == i + 1) s.at.coerceIn(0, s.size - 1) else -1) }
    }

    private fun reveal() {
        if (row == 0) { scroll.smoothScrollTo(0, 0); return }
        val s = strips[row - 1]
        val y = scroll.scrollY
        val head = covered.top + context.dp(10)
        val foot = covered.bottom + context.dp(10)
        val to = if (s.bottom + foot > y + height) s.bottom + foot - height else if (s.top - head < y) s.top - head else return
        scroll.smoothScrollTo(0, to)
    }

    private fun step(code: Int): Boolean {
        if (!ring) { ring = true; mark(); reveal(); return true }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> { if (row == 0) return false; enter(row - 1) }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (row >= strips.size) return false; enter(row + 1) }
            else -> {
                val by = if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                if (row == 0) {
                    val to = button + by
                    if (to !in buttons().indices) return true
                    button = to
                } else {
                    val s = strips[row - 1]
                    val to = s.at + by
                    if (to !in 0 until s.size) return true
                    s.at = to
                }
            }
        }
        Feedback.give(Feedback.Kind.MOVE)
        mark()
        reveal()
        if (row > 0) strips[row - 1].let { pick(it.game(it.at)) }
        return true
    }

    /** Keeps the column while moving through a grid. */
    private fun enter(to: Int) {
        val from = strips.getOrNull(row - 1); val s = strips.getOrNull(to - 1)
        if (from != null && s != null && from.shelf.grid && s.shelf.grid) s.at = min(from.at, s.size - 1)
        row = to
    }

    private fun press() {
        if (row == 0) buttons().getOrNull(button)?.performClick()
        else strips[row - 1].let { touched(it.game(it.at), it.save(it.at)) }
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean = when (code) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { armed = false; games.isNotEmpty() && step(code) }
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (e.repeatCount == 0) armed = true; true }
        else -> super.onKeyDown(code, e)
    }

    override fun onKeyUp(code: Int, e: KeyEvent): Boolean = when (code) {
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
            if (armed && !e.isCanceled && games.isNotEmpty()) { if (ring) press() else { ring = true; mark() } }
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
        if (e.actionMasked == MotionEvent.ACTION_DOWN && ring) { ring = false; mark() }
        return super.dispatchTouchEvent(e)
    }

    internal companion object { val reader = Executors.newSingleThreadExecutor() }
}

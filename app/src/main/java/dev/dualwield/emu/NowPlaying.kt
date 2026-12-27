package dev.dualwield.emu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The lower screen while a one-screen game runs. Everything is touch only. The Saves button opens a glass sheet with the
 * save slots, each with a small picture of the moment it was saved.
 */
class NowPlaying(c: Context, private val rom: Store.Game, private val hasStates: Boolean, private val actions: Actions) : GamePage(c) {
    interface Actions {
        fun stateFile(slot: Int): File
        fun save(slot: Int)
        fun load(slot: Int)
        fun menu()
        fun fast()
        fun swap()
    }

    private val saves = GlassPill(c, base, "save", "Saves") { openSaves() }
    private val stars = Stars(c)
    private val time = c.label("", 15f, 700)
    private val fastButton: LiquidGlass
    private var fast = false
    private var slots: LinearLayout? = null
    private var mine = 0f
    private var played = PlayTime.seconds(c, rom)
    private var stored = played
    private var last = 0L
    private var ticks = 0

    init {
        fastButton = c.glassButton(base, "fast", "Fast forward", 46) { actions.fast() } as LiquidGlass
        column.addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            if (hasStates) addView(saves, LinearLayout.LayoutParams(0, c.dp(46), 1f))
            addView(stars, LinearLayout.LayoutParams(0, c.dp(46), 1.1f).apply { if (hasStates) marginStart = c.dp(14) })
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(12) })
        column.addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(time)
                addView(c.label("Played", 11f, 500, INK_MUTED).apply { setPadding(0, c.dp(4), 0, 0) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            for (b in listOf(fastButton, c.glassButton(base, "swap", "Swap screens", 46) { actions.swap() },
                c.glassButton(base, "pause", "Menu", 46, solid = true) { actions.menu() }))
                addView(b, LinearLayout.LayoutParams(c.dp(46), c.dp(46)).apply { marginStart = c.dp(9) })
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(12) })

        mine = Store.ratings(c).getFloat(rom.file.path, 0f)
        stars.onPick = { mine = it; Store.ratings(c).edit().putFloat(rom.file.path, it).apply() }
        stars.show(mine, mine > 0)
        time.text = PlayTime.text(played)
        show(rom)
        refresh(false)
    }

    override fun onDetails(d: GameDetails?) {
        val rating = d?.info?.rating
        if (mine == 0f && rating != null) stars.show(rating, false)
    }

    override fun tint(color: Int) {
        super.tint(color)
        stars.tint(color)
        saves.icon.setImageDrawable(IconDrawable("save", color))
        showFast()
    }

    private fun showFast() {
        fastButton.isSelected = fast
        (fastButton.getChildAt(0) as ImageView).setImageDrawable(IconDrawable("fast", if (fast) accent else INK))
    }

    fun refresh(fast: Boolean) {
        this.fast = fast
        showFast()
        val used = (1..SLOTS).count { actions.stateFile(it).isFile }
        saves.label.text = if (used > 0) "Saves · $used" else "Saves"
        fillSlots()
    }

    /** Once a second. */
    fun fps(v: Float) {
        speed(if (v > 0) "${v.roundToInt()} fps" else "")
        val now = SystemClock.elapsedRealtime()
        val before = played
        if (last != 0L && v > 0) played += ((now - last) / 1000f).roundToInt().coerceIn(0, 3)
        last = now
        if (played / 60 != before / 60) time.text = PlayTime.text(played)
        if (++ticks % 30 == 0) { readBattery(); store() }
    }

    private fun store() { if (played != stored) { stored = played; PlayTime.set(context, rom, played) } }

    override fun onDetachedFromWindow() { store(); super.onDetachedFromWindow() }

    // ------------------------------------------------------------ saves

    private fun openSaves() {
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        slots = list
        fillSlots()
        openSheet("Saves", list)
    }

    override fun closeSheet(animate: Boolean) { slots = null; super.closeSheet(animate) }

    private fun fillSlots() {
        val list = slots ?: return
        val c = context
        list.removeAllViews()
        for (n in 1..SLOTS) {
            val f = actions.stateFile(n)
            val used = f.isFile
            list.addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(thumb(f, n), LinearLayout.LayoutParams(c.dp(80), c.dp(50)))
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(c.label("Slot $n", 16f, 600))
                    addView(c.label(if (used) DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(f.lastModified())) else "Empty",
                        13f, 400, INK_MUTED, 2).apply { setPadding(0, c.dp(4), 0, 0) })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = c.dp(14) })
                if (used) addView(c.pill("Load") { actions.load(n); closeSheet() }.apply { isFocusable = false })
                addView(c.pill("Save") { actions.save(n) }.apply { isFocusable = false })
            }, LinearLayout.LayoutParams(-1, c.dp(62)))
        }
    }

    private fun thumb(state: File, n: Int) = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(0x1FFFFFFF)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, context.dp(10).toFloat())
        }
        val p = picture(state)
        // A picture from an older save in this slot would be misleading.
        val shot = if (state.isFile && abs(p.lastModified() - state.lastModified()) < 20_000) runCatching { BitmapFactory.decodeFile(p.path) }.getOrNull() else null
        if (shot != null) { setImageBitmap(shot); contentDescription = "Picture of slot $n" }
        else {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = context.dp(15)
            setPadding(pad, pad, pad, pad)
            setImageDrawable(IconDrawable(if (state.isFile) "picture" else "slot", 0x59FFFFFF))
        }
    }

    companion object {
        private const val SLOTS = 5
        private fun picture(state: File) = File(state.path + ".jpg")

        /** Keeps a small picture of the game next to a state. Reads what is on screen, so it works for every core. */
        fun snapshot(from: SurfaceView, state: File, done: () -> Unit) {
            if (from.width <= 0 || from.height <= 0 || !from.holder.surface.isValid) return
            val b = Bitmap.createBitmap(384, 384 * from.height / from.width, Bitmap.Config.ARGB_8888)
            val ui = Handler(Looper.getMainLooper())
            runCatching {
                PixelCopy.request(from, b, { result ->
                    if (result == PixelCopy.SUCCESS) thread {
                        val ok = runCatching { picture(state).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 85, it) } }.isSuccess
                        if (ok) ui.post(done)
                    }
                }, ui)
            }
        }
    }
}

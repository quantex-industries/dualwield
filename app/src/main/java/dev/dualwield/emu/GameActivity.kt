package dev.dualwield.emu

import android.view.ViewGroup
import android.net.Uri
import android.app.ActivityOptions
import android.app.Activity
import android.app.Presentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import org.json.JSONArray
import java.io.File
import kotlin.concurrent.thread

class GameActivity : Activity() {
    private lateinit var sys: Sys
    private lateinit var rom: File
    private lateinit var view: SurfaceView
    private lateinit var engine: Engine
    private val ui = Handler(Looper.getMainLooper())
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var bottom: BottomScreen? = null
    private var swap = false
    private var fast = false
    private var slot = 1
    private var menuOpen = false
    private var resumed = false
    private var closing = false
    private var controlsOpen = false
    private var guide: PauseGuide? = null
    @Volatile private var wideCode: String? = null
    private lateinit var input: InputMapper
    private var loading: Loading? = null

    private val friends by lazy { NetUi(object : NetHost {
        override val activity get() = this@GameActivity
        override val guide get() = this@GameActivity.guide
        override val game get() = Store.Game(rom, sys)
        override val playing = true
        override val root get() = if (closing) null else view.parent as? FrameLayout
        override fun openParty() = showMenu("Party & chat")
        override fun closeGuide() = this@GameActivity.closeGuide()
        override fun hold(on: Boolean) { menuOpen = on; ui.post { updatePause(); hideBars() } }
        override val together get() = netGame != null
        /** The game starts again, so that everybody begins at the same point and with the right settings. */
        override fun hosting() {
            startActivity(Intent(this@GameActivity, LaunchActivity::class.java).putExtra("rom", rom.path).putExtra("system", sys.id)
                .putExtra("net_session", "host").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }) }
    @Volatile private var net: NetSession? = null
    private var netGame: NetGame? = null

    /** From any thread. */
    fun loading(done: Int, total: Int) { ui.post { loading?.shaders(done, total) } }
    /** After "Restart game" the window is gone already. Then it comes back for as long as the engine is [busy]. */
    fun preparing(busy: () -> Boolean, stop: () -> Unit) { ui.post {
        if (loading == null && !isFinishing) {
            val late = Loading(this, Store.Game(rom, sys))
            loading = late
            preparingAgain = true
            (view.parent as FrameLayout).addView(late)
            late.postDelayed(object : Runnable { override fun run() {
                if (busy()) late.postDelayed(this, 500)
                else { preparingAgain = false; (late.parent as? FrameLayout)?.removeView(late); if (loading === late) loading = null }
            } }, 500)
        }
        loading?.prepare(stop)
    } }
    private var preparingAgain = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Feedback.load(this)
        val path = intent.getStringExtra("path")
        if (path == null) { finish(); return }
        rom = File(path)
        sys = Sys.valueOf(intent.getStringExtra("system")!!)
        if (intent.getStringExtra("net_session") != null && sys in GameHash.TOGETHER) netGame = NetGame(this, sys) { onNativeEvent(EV_MESSAGE, it) }
        Switch.second = sys == Sys.SWITCH2
        Capture.attach(this, Store.Game(rom, sys).title)
        engine = if (sys.isSwitch) SwitchEngine(this, ::screenShape, ::onNativeEvent) else CoreEngine
        val p = Store.prefs(this)
        swap = p.getBoolean("swap_${sys.id}", false)
        input = InputMapper(engine, Controls.load(this), Controls.stickAsDpad(this, sys, rom.name), ::shortcut)

        menuKeys = HoldButton.keys(Controls.load(this))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = SurfaceView(this).apply {
            holder.setFormat(PixelFormat.RGBX_8888)
            holder.addCallback(SurfaceLink(0))
            setOnTouchListener { _, e -> touch(0, e) }
        }
        if (sys.isSwitch) loading = Loading(this, Store.Game(rom, sys))
        setContentView(FrameLayout(this).apply { setBackgroundColor(Color.BLACK); addView(view); loading?.let { addView(it) } })
        hideBars()

        val filter = IntentFilter(ACTION_STOP)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stopReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(stopReceiver, filter, "$packageName.NONE", null)
        displays.registerDisplayListener(displayListener, ui)
        applyDisplay()
        LaunchActivity.mark(this).writeText(rom.path)
        thread { runCatching { boot() }.onFailure { onNativeEvent(EV_FATAL, it.message ?: "The game could not be started.") } }
    }

    /** The system log only holds the last game, so the speed also goes into each game's own log. */
    private val speedLog = object : Runnable {
        override fun run() {
            if (closing || isDestroyed) return
            if (resumed && !menuOpen && Logs.active) Logs.add("Speed: ${"%.1f".format(engine.fps())} fps, ${runCatching { Boost.heat(this@GameActivity) }.getOrNull()}")
            ui.postDelayed(this, 10_000)
        }
    }

    /** Off the main thread: unzipping and driver installation can take a moment. */
    private fun boot() {
        if (sys.isSwitch && SwitchSettings.on(this, SwitchSettings.SUSTAINED) && getSystemService(PowerManager::class.java).isSustainedPerformanceModeSupported)
            ui.post { window.setSustainedPerformanceMode(true) }
        Store.prepareFolders()
        if (sys == Sys.PS2) Store.installPs2Resources(this)
        val game = Store.unpack(this, rom, sys)
        val name = rom.nameWithoutExtension
        var sram = File(Store.saves(sys), "$name.srm")
        // First run: pick up an existing battery save stored next to the game.
        if (!sram.exists() && sys != Sys.PS2 && engine.libretro) listOf("sav", "srm").map { File(rom.parentFile, "$name.$it") }
            .firstOrNull { it.isFile }?.copyTo(sram)

        when {
            sys.isSwitch -> (engine as SwitchEngine).link = netGame?.room()
            sys == Sys.XBOX -> netGame?.xbox(File(applicationInfo.nativeLibraryDir, "libcore_${sys.core}.so"))
            else -> net = netGame?.session()
        }

        val p = Store.prefs(this)
        if (p.getBoolean("driver_trial", false)) {
            // The previous start with a custom driver never reached a stable picture.
            Driver.crashed(this, sys)
            p.edit().putBoolean("driver_trial", false).commit()
            onNativeEvent(EV_MESSAGE, "The last start crashed, so ${sys.label} now uses the system graphics driver.")
        }
        val (driverDir, driverName) = Driver.resolve(this, sys)
        if (driverName.isNotEmpty()) Store.prefs(this).edit().putBoolean("driver_trial", true).commit()

        val options = LinkedHashMap(sys.defaults)
        // Without a working Turnip the Vulkan renderer stays black on Adreno, so draw on the CPU instead.
        if (sys == Sys.N64 && driverName.isEmpty() && Driver.isAdreno()) options["mupen64plus-rdp-plugin"] = "angrylion|parallel"
        options += Picture.options(this, sys)
        for ((k, v) in p.all) if (k.startsWith("opt_${sys.id}/")) options[k.substringAfter('/')] = v.toString()
        net?.let { n -> val o = n.options(options.toMap()); options.clear(); options.putAll(o); sram = n.prepare(this, sram) }
        val driverId = Driver.selected(this, sys)
        val driver = if (driverName.isEmpty()) "system" else "${Driver.name(this, driverId)} ${Driver.version(this, driverId)}".trim()
        Logs.start(this, "${sys.label}: ${rom.name}\nGraphics driver: $driver\nCore options: $options\nLeft stick as D-pad: ${Controls.stickAsDpad(this, sys, rom.name)}")
        ui.postDelayed(speedLog, 10_000)
        (engine as? SwitchEngine)?.let { it.play(game, Store.cleanTitle(name), driverDir, driverName); return }
        val libs = applicationInfo.nativeLibraryDir
        Native.start(this, sys.ordinal, arrayOf(
            "$libs/libcore_${net?.core ?: sys.core}.so", game.path, Store.system.path, (net?.takeIf { it.guest }?.folder(this) ?: Store.saves(sys)).path, sram.path,
            "$libs/", driverDir, driverName,
        ), options.flatMap { listOf(it.key, it.value) }.toTypedArray())
        net?.connect(this) { onNativeEvent(EV_MESSAGE, it) }
        if (net?.sync == true) return   // codes would make the games differ
        wideCode = Picture.wideCode(this, game, sys)
        if (Picture.wide(this)) wideCode?.let { Native.setCheat(it, true) }
    }

    private inner class SurfaceLink(val index: Int) : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) {}
        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = engine.setSurface(index, h.surface)
        override fun surfaceDestroyed(h: SurfaceHolder) = engine.setSurface(index, null)
    }

    /** Width divided by height of the screen the game is on. */
    private fun screenShape(): Float {
        val v = (if (swap) bottom?.picture else null) ?: view
        return if (v.width > 0 && v.height > 0) v.width.toFloat() / v.height else 16f / 9
    }

    // ------------------------------------------------------------ second screen

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = syncBottom()
        override fun onDisplayRemoved(id: Int) = syncBottom()
        override fun onDisplayChanged(id: Int) {}
    }

    private fun syncBottom() {
        val mine = display?.displayId ?: Display.DEFAULT_DISPLAY
        val target = if (!resumed || closing) null
            else displays.screens().firstOrNull { it.displayId != mine }
        if (target?.displayId == bottom?.display?.displayId) return
        closeGuide(now = true)
        bottom?.dismiss()
        bottom = null
        if (target != null) bottom = runCatching { BottomScreen(target).also { it.show() } }.getOrNull()
        syncTop()
    }

    /** The Switch engine draws to one window and only moves to another when that one is gone. */
    private fun syncTop() {
        if (!engine.libretro) view.visibility = if (swap && bottom != null) View.INVISIBLE else View.VISIBLE
    }

    private inner class BottomScreen(display: Display) : Presentation(this, display) {
        private lateinit var surface: SurfaceView
        private lateinit var panel: NowPlaying
        private lateinit var root: FrameLayout
        fun cover(v: View) = root.addView(v, FrameLayout.LayoutParams(-1, -1))
        val picture get() = if (::surface.isInitialized) surface else null

        override fun onCreate(state: Bundle?) {
            super.onCreate(state)
            window!!.lowerScreen()
            surface = SurfaceView(context).apply {
                holder.setFormat(PixelFormat.RGBX_8888)
                holder.addCallback(SurfaceLink(1))
                setOnTouchListener { _, e -> touch(1, e) }
            }
            panel = NowPlaying(context, Store.Game(rom, sys), engine.libretro, object : NowPlaying.Actions {
                override fun stateFile(slot: Int) = this@GameActivity.stateFile(slot)
                override fun save(slot: Int) {
                    this@GameActivity.slot = slot
                    saveState()
                }
                override fun load(slot: Int) { this@GameActivity.slot = slot; loadState() }
                override fun menu() = showMenu()
                override fun fast() = toggleFast()
                override fun swap() = toggleSwap()
            })
            root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK); addView(surface); addView(panel) }
            setContentView(root)
            setCancelable(false)
            refresh()
            tick()
        }

        fun refresh() {
            val game = sys == Sys.NDS || swap
            surface.visibility = if (game) View.VISIBLE else View.GONE
            panel.visibility = if (game) View.GONE else View.VISIBLE
            panel.refresh(fast)
        }

        private fun tick() {
            if (!isShowing && bottom !== this && bottom != null) return
            panel.fps(engine.fps())
            if (!closing) ui.postDelayed({ if (bottom === this) tick() }, 1000)
        }
    }

    private fun nextSlot() { slot = slot % 5 + 1 }

    // ------------------------------------------------------------ actions

    private fun applyDisplay() {
        val p = Store.prefs(this)
        val wide = Picture.wide(this)
        engine.setDisplay(p.getInt("filter", 0), p.getBoolean("integer", false), swap, wide, Picture.match(this))
        if (sys == Sys.NDS) Native.setDsLayout(Picture.ds(this).ordinal, Picture.dsCorner(this), Picture.dsSize(this))
    }

    private fun toggleWide() {
        val on = !Picture.wide(this)
        Picture.setWide(this, on)
        applyDisplay()
        for ((k, v) in Picture.options(this, sys)) engine.setOption(k, v)
        wideCode?.let { Native.setCheat(it, on) }
        if (sys == Sys.PS2 || (sys == Sys.NDS && wideCode != null && !on) || (engine as? SwitchEngine)?.canWiden == true) toast("Restart the game to finish the change")
    }

    private fun toggleMatch() {
        Picture.setMatch(this, !Picture.match(this))
        applyDisplay()
        for ((k, v) in Picture.options(this, sys)) engine.setOption(k, v)
        if (sys == Sys.N64) toast("Applies the next time you start the game")
    }

    private fun toggleSwap() {
        swap = !swap
        Store.prefs(this).edit().putBoolean("swap_${sys.id}", swap).commit()
        applyDisplay()
        bottom?.refresh()
        syncTop()
    }

    private fun toggleFast() { if (net != null) { toast("Not while you play together"); return }; fast = !fast; engine.setFastForward(fast); bottom?.refresh() }
    private fun stateFile(n: Int = slot) = Saves.file(Store.Game(rom, sys), n)
    private fun saveState() {
        if (!engine.libretro) return
        if (!swap) NowPlaying.snapshot(view, stateFile()) { bottom?.refresh(); guide?.rebuild() }
        Native.saveState(stateFile().path)
    }
    private fun loadState() { if (engine.libretro) Native.loadState(stateFile().path) }

    /** The pause screen: beside the game with one screen, and on the lower screen if there is one. */
    private fun showMenu(page: String? = null) {
        if (menuOpen || controlsOpen || closing || guide != null) return
        val below = bottom
        val tabs = guideTabs()
        val g = PauseGuide(below?.context ?: this, below != null, tabs, tabs.indexOfFirst { it.name == page }) { closeGuide() }
        guide = g
        friends.dropBanner()
        updatePause()
        if (below != null) below.cover(g) else (view.parent as FrameLayout).addView(g, FrameLayout.LayoutParams(-1, -1))
        // A paused DS game is drawn again with every change. The others show the picture from the moment of the pause.
        Frost.take(view) { f, still -> if (guide === g) g.behind(f, if (below == null && sys != Sys.NDS) still else null) }
    }
    private var menuKeys = emptySet<Int>()

    private fun closeGuide(now: Boolean = false) {
        val g = guide ?: return
        guide = null
        g.leave(now) { (g.parent as? ViewGroup)?.removeView(g) }
        // After the event that closed it, so the game does not see half of a press.
        ui.post { updatePause(); hideBars() }
    }

    private fun guideTabs(): List<GuideTab> {
        val a = this
        val state = HomeState(Store.Game(rom, sys), { GuideLibrary.get(this) { guide?.rebuild() } }, null, null) { guide?.follow(it) }
        return listOf(
            GuideTab("DualWield", "handheld") {
                homePage(a, rom, state, { library(false) }, { library(true) }) { g -> if (g.file == rom) closeGuide() else change(g) }
            },
            GuideTab("Party & chat", "party", live = true, alert = { NetHub.news() }) { partyPage(a, friends, "I'm playing ${Store.cleanTitle(rom.nameWithoutExtension)} (${sys.label}). Join me!") },
            GuideTab("Game", "gamepad") { gameRows(this) },
            GuideTab("Share", "camera") { sharePage(a, { bottom?.picture }) { closeGuide() } },
            GuideTab("Account", "person", live = true, alert = { NetHub.requests > 0 }, picture = { Pfp.mine(this) }) {
                accountPage(a, friends)
                row(MenuItem("Controls", null, "remap") { showControls() })
                row(MenuItem("${sys.label} settings", null, "gear") { showOptions() })
            },
        )
    }

    private fun gameRows(b: GuideBuilder) = b.apply {
        header(Store.Game(rom, sys))
        row(MenuItem("Resume", null, "play") { closeGuide() })
        // Switch games save by themselves.
        if (engine.libretro) row(MenuItem("Save states", null, "save") { page("Save states") {
            val g = Store.Game(rom, sys)
            for (n in 1..Saves.SLOTS) {
                val s = stateFile(n).takeIf { it.isFile }?.let { Save(g, n, it) }
                slot(n, s, { slot = n; loadState(); closeGuide() }) { slot = n; saveState() }
            }
        } })
        row(MenuItem("Screen", if (sys == Sys.NDS && bottom == null) Picture.ds(this@GameActivity).label else null, "picture") { page("Screen") {
            if (sys == Sys.NDS && bottom == null) dsRows(this)
            pictureRows(this)
        } })
        if (bottom != null) row(MenuItem("Swap screens", null, "swap") { toggleSwap(); closeGuide() })
        row(MenuItem("Fast forward", if (fast) "On" else "Off", "fast") { toggleFast(); rebuild() })
        row(MenuItem("Controls", null, "remap") { showControls() })
        row(MenuItem("${sys.label} settings", null, "gear") { showOptions() })
        row(MenuItem("Restart game", null, "restart") { engine.reset(); closeGuide() })
        row(MenuItem("Quit game", null, "quit") { closeGuide(); shutdown() })
    }

    /** Goes to the library. The game stays paused behind it, and starting it again comes back to this moment. */
    private fun library(all: Boolean) {
        startActivity(Intent(this, MainActivity::class.java).putExtra("all", all)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())
        closeGuide(now = true)
    }

    /** Ends this game for another one, which the library then starts. */
    private fun change(g: Store.Game) = glassMenu("Start ${g.title}?", listOf(
        MenuItem("Start", null, "play") {
            startActivity(Intent(this, LaunchActivity::class.java).putExtra("rom", g.file.path).putExtra("system", g.system.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        },
        MenuItem("Cancel", null, "back") {}), "This closes ${Store.cleanTitle(rom.nameWithoutExtension)}. What you did not save in it is lost.")

    private fun dsRows(b: GuideBuilder) {
        val now = Picture.ds(this)
        fun set(key: String, v: Int) { Picture.set(this, key, v); applyDisplay(); b.rebuild() }
        b.heading("Screen layout")
        b.layouts(now) { set("ds_layout", it.ordinal) }
        if (now == DsLayout.BLEND) {
            val corner = Picture.dsCorner(this); val size = Picture.dsSize(this)
            b.row(MenuItem("Small screen", Picture.CORNERS[corner], "slot") { set("ds_corner", (corner + 1) % 4) })
            b.row(MenuItem("Its size", Picture.SIZES[size], "scale") { set("ds_size", (size + 1) % 3) })
        }
        b.row(MenuItem(if (now == DsLayout.SIDE || now == DsLayout.STACKED) "Swap screens" else "Big screen", if (swap) "Bottom first" else "Top first", "swap") { toggleSwap(); b.rebuild() })
        b.heading("Picture")
    }

    private fun pictureRows(b: GuideBuilder) {
        val at = Store.prefs(this)
        if (engine.libretro) {
            val filter = at.getInt("filter", 0)
            b.row(MenuItem("Picture", listOf("Sharp", "Smooth", "Pixel exact")[filter], "picture") { at.edit().putInt("filter", (filter + 1) % 3).commit(); applyDisplay(); b.rebuild() })
        }
        b.row(wideItem { toggleWide(); b.rebuild() })
        if (!engine.libretro) return
        b.row(MenuItem("Match screen resolution", if (Picture.match(this)) "On" else "Off", "scale") { toggleMatch(); b.rebuild() })
        // Whole-number scaling needs borders, so it is only offered without widescreen.
        val whole = at.getBoolean("integer", false)
        if (!Picture.wide(this) && (sys == Sys.NDS || sys == Sys.GBA)) b.row(MenuItem("Whole-number scaling", if (whole) "On" else "Off", "scale") {
            at.edit().putBoolean("integer", !whole).commit(); applyDisplay(); b.rebuild()
        })
    }

    /** Says whether the game really shows more or is only stretched. PS2 patches are found inside the core. */
    private fun wideItem(action: () -> Unit): MenuItem {
        val kind = when {
            !Picture.wide(this) -> "Off"
            sys == Sys.PS2 || (sys.isSwitch && screenShape() <= SwitchEngine.WIDE) -> "On"
            wideCode != null || (engine as? SwitchEngine)?.wideView == true -> "On, wider view"
            else -> "On, stretched"
        }
        return MenuItem("Widescreen", kind, "wide", action)
    }

    private fun showControls() {
        controlsOpen = true
        updatePause()
        controlsMenu(game = sys to rom.name) {
            input = InputMapper(engine, Controls.load(this), Controls.stickAsDpad(this, sys, rom.name), ::shortcut)
            menuKeys = HoldButton.keys(Controls.load(this))
            controlsOpen = false
            updatePause()
            guide?.rebuild()
            hideBars()
        }
    }

    private fun shortcut(t: Controls.Target) { ui.post {
        when (t) {
            Controls.Target.MENU -> showMenu()
            Controls.Target.FAST -> toggleFast()
            Controls.Target.SAVE -> saveState()
            Controls.Target.LOAD -> loadState()
            else -> {}
        }
    } }

    private fun showOptions(selected: Int = 0) {
        if (sys.isSwitch) {
            var told = false
            SwitchSettings.Menu(this, { title, items, note, at -> ui.post { dialog(title, items, at, note) } }, null) { o, v ->
                engine.setOption(o.key, v)
                if (o.restart && !told) { told = true; toast("Restart the game to apply this") }
            }.top()
            return
        }
        val all = JSONArray(engine.options())
        val rows = (0 until all.length()).map { all.getJSONObject(it) }
        ui.post { dialog("${sys.label} settings", rows.mapIndexed { i, o ->
            val v = o.getJSONArray("values")
            val choices = (0 until v.length()).map { v.getJSONArray(it) }
            val current = choices.indexOfFirst { it.getString(0) == o.getString("value") }
            MenuItem(o.getString("label"), choices.getOrNull(current)?.getString(1) ?: o.getString("value")) {
                ui.post { dialog(o.getString("label"), choices.mapIndexed { k, c ->
                    MenuItem(c.getString(1), null, if (k == current) "check" else null) {
                        val value = c.getString(0)
                        engine.setOption(o.getString("key"), value)
                        Logs.add("Setting ${o.getString("key")} = $value")
                        Store.prefs(this).edit().putString("opt_${sys.id}/${o.getString("key")}", value).commit()
                        if (o.getString("label").contains("restart", true)) toast("Applies the next time you start the game")
                        showOptions(i)
                    }
                }, maxOf(current, 0)) }
            }
        }, selected) }
    }

    private fun dialog(title: String, items: List<MenuItem>, selected: Int = 0, note: String? = null) {
        menuOpen = true
        updatePause()
        glassMenu(title, items, note, selected) { menuOpen = false; ui.post { updatePause(); hideBars(); guide?.rebuild() } }
    }

    private fun updatePause() {
        val pause = !resumed || menuOpen || controlsOpen || guide != null
        if (pause) releaseInput()
        engine.setPaused(pause)
    }

    // ------------------------------------------------------------ input

    private fun touch(window: Int, e: MotionEvent): Boolean {
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> 0
            MotionEvent.ACTION_MOVE -> 1
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 2
            else -> return true
        }
        engine.touch(window, e.x, e.y, action)
        return true
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // Short press: the guide. Held for 3 seconds: a clip.
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_MODE && KeyEvent.KEYCODE_BUTTON_MODE in menuKeys || guide == null && e.keyCode in menuKeys)
            return HoldButton.key(this, e) { if (guide != null) closeGuide() else showMenu() }
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_START) {
            if (guide != null) return HoldButton.key(this, e) { closeGuide() }
            // The game gets it as well.
            HoldButton.key(this, e) {}
        }
        guide?.let { return it.key(e) || super.dispatchKeyEvent(e) }
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) showMenu()
            return true
        }
        if (::input.isInitialized && input.key(e)) return true
        // Android goes to its home screen if nobody takes the Xbox button.
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) { if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) showMenu(); return true }
        return super.dispatchKeyEvent(e)
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        // Unused stick movement becomes direction keys, which the pause screen understands.
        if (guide != null || !::input.isInitialized || !e.isFromSource(InputDevice.SOURCE_JOYSTICK))
            return super.dispatchGenericMotionEvent(e)
        input.motion(e)
        return true
    }

    private fun releaseInput() {
        if (::input.isInitialized) input.release()
        engine.touch(0, 0f, 0f, 2)
    }

    // ------------------------------------------------------------ native events

    /** Called from native threads. */
    fun onNativeEvent(type: Int, text: String) {
        // melonDS DS clears its on-screen text with blank messages, and always mentions the missing user name.
        if (type == EV_MESSAGE && (text.isBlank() || text.startsWith("Failed to get username"))) return
        if (type != EV_RUMBLE) Logs.add("Event $type: $text")
        if (type == EV_RUNNING) Store.prefs(this).edit().putBoolean("driver_trial", false).commit()
        ui.post {
            if ((type == EV_RUNNING && !preparingAgain) || type == EV_FATAL) loading?.let { (it.parent as? FrameLayout)?.removeView(it); loading = null }
            when (type) {
                EV_MESSAGE -> { toast(text); bottom?.refresh(); guide?.rebuild() }
                // The library asked for a saved moment. Cores can take one only when the game really runs.
                EV_RUNNING -> intent.getIntExtra("slot", 0).takeIf { it > 0 }?.let { intent.removeExtra("slot"); slot = it; loadState() }
                EV_CORE_EXIT -> shutdown()
                EV_NET -> net?.text(text)?.let(::toast)
                EV_RUMBLE -> rumble(text.toIntOrNull() ?: 0)
                EV_FATAL -> {
                    Store.prefs(this).edit().putBoolean("driver_trial", false).commit()
                    if (!isFinishing) glassMessage("Cannot start this game", text, "Close", onCancel = { shutdown() }) { shutdown() }
                }
            }
        }
    }

    private fun rumble(amp: Int) {
        @Suppress("DEPRECATION") val v = getSystemService(VIBRATOR_SERVICE) as? Vibrator ?: return
        if (amp <= 0 || !resumed) v.cancel()
        else v.vibrate(VibrationEffect.createOneShot(1000, if (v.hasAmplitudeControl()) amp.coerceIn(1, 255) else VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun toast(s: String) { if (s.isNotBlank()) Toast.makeText(this, s, if (s.length > 60) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show() }

    // ------------------------------------------------------------ lifecycle

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = shutdown()
    }

    override fun onStart() { super.onStart(); if (::sys.isInitialized) friends.start() }

    override fun onResume() {
        super.onResume()
        resumed = true
        hideBars()
        syncBottom()
        updatePause()
        homeKey.resume()
    }

    private val homeKey by lazy { HomeKey(this) }

    override fun onPause() {
        homeKey.pause()
        resumed = false
        updatePause()  // also writes the save file
        super.onPause()
    }

    override fun onStop() {
        if (::sys.isInitialized) friends.stop()
        syncBottom()   // give the bottom screen back to the frontend
        // Leaving normally is not a driver crash.
        if (!closing) Store.prefs(this).edit().putBoolean("driver_trial", false).commit()
        super.onStop()
    }

    override fun onWindowFocusChanged(focus: Boolean) { super.onWindowFocusChanged(focus); if (focus) hideBars() }

    /** Ends the game and this process. Cores keep global state, so every game gets a fresh one. */
    private fun shutdown() {
        if (closing) return
        closing = true
        LaunchActivity.mark(this).delete()
        Logs.add("Game closed at %.0f fps".format(engine.fps()))
        Store.prefs(this).edit().putBoolean("driver_trial", false).commit()
        bottom?.dismiss()
        bottom = null
        thread {
            engine.stop(6000)
            netGame?.close()
            ui.post {
                finishAndRemoveTask()
                ui.postDelayed({ Process.killProcess(Process.myPid()) }, 250)
            }
        }
    }

    override fun onDestroy() {
        if (::sys.isInitialized) {
            displays.unregisterDisplayListener(displayListener)
            runCatching { unregisterReceiver(stopReceiver) }
            if (!closing) { engine.stop(3000); Process.killProcess(Process.myPid()) }
        }
        super.onDestroy()
    }

    private fun hideBars() = window.hideBars()

    companion object {
        const val ACTION_STOP = "dev.dualwield.emu.STOP"
        const val EV_MESSAGE = 0
        const val EV_FATAL = 1
        const val EV_RUNNING = 2
        const val EV_CORE_EXIT = 3
        const val EV_RUMBLE = 4
        const val EV_NET = 5
    }
}

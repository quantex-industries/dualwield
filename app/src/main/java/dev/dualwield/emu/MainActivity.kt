package dev.dualwield.emu

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.app.Presentation
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private class Tab(val name: String, val title: String, val system: Sys?)
    private val tabs = listOf(Tab("All", "Library", null), Tab("DS", "Nintendo DS", Sys.NDS),
        Tab("GBA", "Game Boy Advance", Sys.GBA), Tab("N64", "Nintendo 64", Sys.N64), Tab("PS2", "PlayStation 2", Sys.PS2),
        Tab("Switch", "Switch", Sys.SWITCH), Tab("Switch 2", "Switch 2", Sys.SWITCH2), Tab("Xbox", "Xbox", Sys.XBOX),
        Tab("360", "Xbox 360", Sys.X360), Tab("PS4", "PlayStation 4", Sys.PS4))
    private var games = listOf<Store.Game>()
    private var shown = listOf<Store.Game>()
    private var recent = mapOf<String, Long>()
    private var current: Store.Game? = null
    private var tab = 0
    private var scanning = false
    private var resumed = false
    private var iisuPending = false

    private lateinit var library: LibraryView
    private lateinit var holder: FrameLayout
    private lateinit var bar: GlassTabs
    private lateinit var shelfBar: HorizontalScrollView
    private val covered = Rect()
    private var saves = mapOf<File, List<Save>>()
    private lateinit var blank: View
    private lateinit var empty: TextView
    private lateinit var action: TextView
    private var lower: LowerScreen? = null
    private val displays by lazy { getSystemService(DisplayManager::class.java) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Feedback.load(this)
        Capture.attach(this)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        else @Suppress("DEPRECATION") { window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION }
        compose()
        displays.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        if (state == null) friends.take(intent)
        Update.finished(this)?.let { Notices.installed(this, it); Toast.makeText(this, "DualWield is now version $it", Toast.LENGTH_LONG).show() }
        if (Update.isDue(this)) thread {
            // Quiet when there is no connection or nothing new.
            val r = runCatching { Update.find(this) }.getOrNull() ?: return@thread
            Notices.update(this, r.version)
            runOnUiThread { if (resumed && !isFinishing) offer(r, "Later") {} }
        }
    }

    /** Builds the screen. Again after a rotation, because the bar at the bottom has another shape then. */
    private fun compose() {
        empty = label("", 16f, 400, INK_MUTED, 6).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.25f) }
        action = pill("") {}.apply { isSelected = true }
        blank = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), 0, dp(28), dp(70))
            addView(empty, LinearLayout.LayoutParams(-2, -2))
            addView(action, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(20) })
        }
        holder = FrameLayout(this)
        val backdrop = Backdrop(this).apply { setBackgroundColor(BG); addView(holder); addView(blank) }
        bar = GlassTabs(this, backdrop, tabs.map { it.name }) { select(it) }
        shelfBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFocusable = false
            isFillViewport = true
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER
                clipChildren = false; clipToPadding = false
                addView(bar, LinearLayout.LayoutParams(-2, dp(54)))
            })
            // Ends round, however far it is scrolled.
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, v.height / 2f)
            }
            // The glass bends what is behind it, and that changes as it moves.
            setOnScrollChangeListener { _, _, _, _, _ -> bar.invalidate() }
        }
        val gear = glassButton(backdrop, "gear", "Settings", 54, focus = true) { settings() }
        val guide = glassButton(backdrop, "party", "Friends and guide", 54, focus = true) { openGuide() }
        val dock = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false; clipToPadding = false
            addView(shelfBar, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(16), dp(8), dp(10), dp(10)) })
            addView(guide, LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(8) })
            addView(gear, LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(16) })
        }
        root = FrameLayout(this).apply {
            clipChildren = false
            addView(backdrop, FrameLayout.LayoutParams(-1, -1))
            addView(dock, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            setOnApplyWindowInsetsListener { _, insets ->
                val i = safeArea(insets)
                dock.setPadding(i.left, 0, i.right, i.bottom)
                covered.set(i.left, i.top, i.right, dp(72) + i.bottom)
                library.room(covered)
                insets
            }
        }
        setContentView(root)
        fit(force = true)
        bar.pick(tab)
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        // Settings lie over the old picture of the library.
        panel?.close(now = true)
        closeGuide(now = true)
        friends.dropBanner()
        compose()
        show()
        root.requestApplyInsets()
    }

    private val sideways get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** Puts the right kind of library on the screen: covers to flick through, or shelves. */
    private fun fit(force: Boolean = false) {
        val flow = sideways && Picture.coverFlow(this, lower != null)
        // Lying down there is little height, so the covers get all of it.
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (flow) it.hide(WindowInsets.Type.systemBars()) else it.show(WindowInsets.Type.systemBars())
        }
        if (!force && flow == library is GameFlow) return
        val view = if (flow) GameFlow(this, host) else TvLibrary(this, host)
        library = view
        holder.removeAllViews()
        holder.addView(view, FrameLayout.LayoutParams(-1, -1))
        view.room(covered)
        if (!force) show()
        if (panel == null) view.requestFocus()
    }

    private val host = object : LibraryHost {
        override fun chosen(g: Store.Game) = show(g)
        override fun play(g: Store.Game, slot: Int) = this@MainActivity.play(g, slot)
        override fun shuffle() = this@MainActivity.shuffle()
        override fun menu(g: Store.Game) {
            glassMenu(g.title, listOf(MenuItem("Play", null, "play") { play(g) }) +
                saves[g.file].orEmpty().map { s -> MenuItem("Continue", s.label, "save") { play(g, s.slot) } })
        }
    }

    private fun safeArea(insets: WindowInsets): Rect =
        if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).let { Rect(it.left, it.top, it.right, it.bottom) }
        else @Suppress("DEPRECATION") Rect(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)

    override fun onResume() {
        super.onResume()
        resumed = true
        Feedback.load(this)
        syncLower()
        homeKey.resume()
        if (Store.hasAccess(this) && guide == null) HomeKey.offer(this)
        refresh()
        if (iisuPending && Store.hasAccess(this)) { iisuPending = false; addToIisu() }
    }

    private val homeKey by lazy { HomeKey(this) }

    override fun onPause() { homeKey.pause(); super.onPause() }

    private val friends by lazy { NetUi(object : NetHost {
        override val activity get() = this@MainActivity
        override val guide get() = this@MainActivity.guide
        override val game get() = current
        override val playing = false
        override val root get() = this@MainActivity.root
        override fun openParty() = openGuide("Party & chat")
        override fun closeGuide() = this@MainActivity.closeGuide()
        override fun launch(g: Store.Game, session: String) = play(g, session = session)
    }) }

    override fun onStart() { super.onStart(); friends.start() }

    override fun onStop() {
        friends.stop()
        resumed = false
        syncLower()   // the game or the frontend may want that screen
        super.onStop()
    }

    override fun onDestroy() { displays.unregisterDisplayListener(displayListener); super.onDestroy() }

    // ------------------------------------------------------------ second screen

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = syncLower()
        override fun onDisplayRemoved(id: Int) = syncLower()
        override fun onDisplayChanged(id: Int) {}
    }

    /** To try the layout for one screen on a device with two: adb shell am start -n dev.dualwield.emu/.MainActivity --ez one_screen true. Debug builds only. */
    private val oneScreen by lazy { applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && intent.getBooleanExtra("one_screen", false) }

    private fun syncLower() {
        val mine = display?.displayId ?: Display.DEFAULT_DISPLAY
        val target = if (!resumed || oneScreen) null
            else displays.screens().firstOrNull { it.displayId != mine }
        if (target?.displayId != lower?.display?.displayId) {
            lower?.dismiss()
            lower = target?.let { t -> runCatching { LowerScreen(t).also { it.show() } }.getOrNull() }
        }
        lower?.show(current)
        fit()
    }

    /** The chosen game with its details, and play. Touch only; the controller stays with the library. */
    private inner class LowerScreen(display: Display) : Presentation(this, display) {
        private lateinit var page: Page

        override fun onCreate(state: Bundle?) {
            super.onCreate(state)
            window!!.lowerScreen()
            page = Page(context)
            setContentView(page)
            setCancelable(false)
        }

        fun show(g: Store.Game?) = page.show(g)
        fun change(g: Store.Game) { page.show(g); page.bounce() }
    }

    /** The same page the game itself shows below, with Play in place of the in-game buttons. */
    private inner class Page(c: android.content.Context) : GamePage(c) {
        private val stars = Stars(c)
        private val time = c.label("", 15f, 700)
        private val seen = c.label("", 11f, 500, INK_MUTED)
        private val controls: View

        init {
            controls = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false; clipToPadding = false
                addView(LinearLayout(c).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(LinearLayout(c).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(time)
                        addView(seen, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(stars, LinearLayout.LayoutParams(0, c.dp(46), 1.1f).apply { marginStart = c.dp(14) })
                })
                addView(LinearLayout(c).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    clipChildren = false
                    addView(c.glassButton(base, "shuffle", "Surprise me", 50) { shuffle() }, LinearLayout.LayoutParams(c.dp(50), c.dp(50)))
                    addView(GlassPill(c, base, "play", "Play", solid = true) { current?.let(::play) },
                        LinearLayout.LayoutParams(0, c.dp(50), 1f).apply { setMargins(c.dp(10), 0, c.dp(10), 0) })
                    addView(c.glassButton(base, "gear", "Settings", 50) { settings() }, LinearLayout.LayoutParams(c.dp(50), c.dp(50)))
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(12) })
            }
            column.addView(controls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(12) })
        }

        override fun show(g: Store.Game?) {
            controls.visibility = if (g == null) View.INVISIBLE else View.VISIBLE
            if (g != null) {
                @Suppress("DEPRECATION")
                val mine = context.getSharedPreferences("ratings", MODE_MULTI_PROCESS).getFloat(g.file.path, 0f)
                if (g.file != game?.file || mine > 0) stars.show(mine, mine > 0)
                val s = PlayTime.seconds(context, g)
                val at = recent[g.file.path]
                time.text = if (s > 0) PlayTime.text(s) else if (at != null) "Played" else "New"
                seen.text = if (at != null) ago(at) else "Not played yet"
            }
            super.show(g)
        }

        override fun onDetails(d: GameDetails?) {
            val g = game ?: return
            val mine = context.getSharedPreferences("ratings", MODE_PRIVATE).getFloat(g.file.path, 0f)
            val rating = d?.info?.rating
            if (mine == 0f && rating != null) stars.show(rating, false)
        }

        override fun tint(color: Int) { super.tint(color); stars.tint(color) }
    }

    private fun ago(t: Long): String {
        val days = ((System.currentTimeMillis() - t) / 86_400_000L).toInt()
        return when { days <= 0 -> "Played today"; days == 1 -> "Played yesterday"; days < 60 -> "Played $days days ago"; else -> "Played a while ago" }
    }

    private fun shuffle() {
        val pick = shown.filter { it != current }.randomOrNull() ?: return
        library.pick(pick)
    }

    // ------------------------------------------------------------ library

    /** All games in one grid by name, for "My games" in the guide. */
    private var grid = false
    private fun openAll() { select(0); grid = true; show(fresh = true) }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        friends.take(i)
        if (!i.hasExtra("all")) return
        panel?.close(now = true)
        if (i.getBooleanExtra("all", false)) openAll() else select(0)
    }

    private fun select(i: Int) {
        tab = i
        grid = false
        bar.pick(i)
        shelfBar.post { (bar.tab(i)).let { v -> shelfBar.smoothScrollTo(v.left + v.width / 2 - shelfBar.width / 2, 0) } }
        show(fresh = true)
    }

    /** A light tick when the D-pad or stick moved to another part of the screen. The library ticks by itself. */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // Short press: the guide. Held for 3 seconds: a clip.
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) return HoldButton.key(this, e) { if (guide != null) closeGuide() else openGuide() }
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_START && panel == null) return HoldButton.key(this, e) { if (guide != null) closeGuide() else settings(controller = true) }
        guide?.let { return it.key(e) || super.dispatchKeyEvent(e) }
        if (friends.key(e)) return true
        panel?.let { if (it.key(e)) return true }
        if (e.action != KeyEvent.ACTION_DOWN || e.keyCode !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) return super.dispatchKeyEvent(e)
        val focus = currentFocus
        val used = super.dispatchKeyEvent(e)
        root.post { if (currentFocus !== focus) Feedback.give(Feedback.Kind.MOVE) }
        return used
    }

    /** L1/R1 switch tabs, X picks a random game, Start opens settings. */
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        when (code) {
            KeyEvent.KEYCODE_BUTTON_R1 -> { Feedback.give(Feedback.Kind.TAB); select((tab + 1) % tabs.size) }
            KeyEvent.KEYCODE_BUTTON_L1 -> { Feedback.give(Feedback.Kind.TAB); select((tab + tabs.size - 1) % tabs.size) }
            KeyEvent.KEYCODE_BUTTON_X -> if (e.repeatCount == 0) { Feedback.give(Feedback.Kind.TAP); shuffle() }
            KeyEvent.KEYCODE_BUTTON_START -> if (e.repeatCount == 0) settings(controller = true)
            else -> return super.onKeyDown(code, e)
        }
        return true
    }

    private fun refresh() {
        recent = Store.recent(this)
        if (!Store.hasAccess(this)) { show(); return }
        if (scanning) return
        scanning = true
        show()
        thread {
            Store.prepareFolders()
            Media.forget()
            val found = runCatching { Store.scan(this) }.getOrDefault(emptyList())
            val kept = runCatching { Saves.all(found) }.getOrDefault(emptyMap())
            runOnUiThread {
                val first = games.isEmpty()
                games = found; saves = kept; scanning = false; show(fresh = first)
                if (shown.isEmpty()) lower?.show(null)
                // While there was nothing to show, the focus had to go to the button for Settings.
                if (first && panel == null) (library as View).requestFocus()
            }
        }
    }

    /** Makes a game the current one, on both screens. */
    private fun show(g: Store.Game) {
        if (g == current) return
        current = g
        lower?.change(g)
    }

    private fun show(fresh: Boolean = false) {
        val t = tabs[tab]
        val played = games.filter { it.file.path in recent }.sortedByDescending { recent[it.file.path] }
        // Everything together starts with what was played last.
        shown = if (t.system == null) played + games.filter { it.file.path !in recent } else games.filter { it.system == t.system }
        val moments = shown.flatMap { saves[it.file].orEmpty() }.sortedByDescending { it.time }.take(20)
        if (grid) shown = shown.sortedBy { it.title.lowercase() }
        val shelves = ArrayList<Shelf>()
        if (grid) shelves += Shelf("My games · ${shown.size}", shown, grid = true)
        else if (t.system == null && played.isNotEmpty()) shelves += Shelf("Recently played", played)
        if (moments.isNotEmpty() && !grid) shelves += Shelf("Save states", emptyList(), moments)
        if (grid) Unit
        else if (t.system != null) shelves += Shelf(if (shown.size == 1) "${t.title} · 1 game" else "${t.title} · ${shown.size} games", shown, grid = true)
        else {
            for (s in tabs) if (s.system != null) shown.filter { it.system == s.system }.takeIf { it.isNotEmpty() }?.let { shelves += Shelf(s.title, it) }
        }
        val start = if (fresh) shown.maxByOrNull { recent[it.file.path] ?: 0L } else current?.let { c -> shown.firstOrNull { it.file == c.file } }
        library.show(shelves, shown, saves, fresh)
        start?.let(library::pick)
        val access = Store.hasAccess(this)
        val none = !access || shown.isEmpty()
        blank.visibility = if (none) View.VISIBLE else View.GONE
        holder.visibility = if (none) View.INVISIBLE else View.VISIBLE
        action.visibility = if (none && !scanning) View.VISIBLE else View.GONE
        if (!access) {
            empty.text = "DualWield needs access to your files to find games and keep saves in the DualWield folder."
            action.text = "Allow file access"
            action.setOnClickListener { requestAccess() }
        } else {
            empty.text = when {
                scanning -> "Looking for games…"
                else -> "No ${t.system?.label ?: ""} games found. DualWield looks in ROMs folders on internal storage and the SD card.".replace("  ", " ")
            }
            action.text = "Add a game folder"
            action.setOnClickListener { pickFolder() }
        }
    }

    private fun play(g: Store.Game, slot: Int = 0, session: String? = null) {
        Feedback.give(Feedback.Kind.LAUNCH)
        panel?.close(now = true)
        thread { runCatching { LaunchActivity.start(this, g.file, g.system, slot, session) }.onFailure { e -> runOnUiThread {
            if (e is External.Missing) glassMenu(e.app.name, listOf(
                MenuItem("Show it in the Store", null, "store") { showApp(g.system) },
                MenuItem("Cancel", null, null) {}), e.message)
            else message("Cannot start this game", e.message ?: "")
        } } }
    }

    // ------------------------------------------------------------ settings

    private var guide: PauseGuide? = null

    /** The app that plays the games of [s], in the Store. */
    private fun showApp(s: Sys) {
        val app = Shop.of(this, s) ?: return
        openGuide("DualWield")
        guide?.let { g -> g.page("Store") { storePage(this@MainActivity, { closeGuide(); checkUpdate() }, { d -> closeGuide(); chooseDriver(d) }) }; g.open(g.appSheet(this, app, true, null)) }
    }

    /** The same guide as in a game, for the Xbox button. */
    private fun openGuide(page: String? = null) {
        if (guide != null) return
        friends.dropBanner()
        panel?.close(now = true)
        val g = current
        val state = HomeState(g, { if (scanning && games.isEmpty()) null else games }, { closeGuide(); checkUpdate() }, { s -> closeGuide(); chooseDriver(s) }) {
            if (it.kind == Notices.Kind.UPDATE) { closeGuide(); checkUpdate() } else guide?.follow(it)
        }
        val tabs = listOf(GuideTab("DualWield", "handheld") {
            homePage(this@MainActivity, null, state, { closeGuide(); select(0) }, { closeGuide(); openAll() }) { closeGuide(); play(it) }
        }, GuideTab("Party & chat", "party", live = true, alert = { NetHub.news() }) { partyPage(this@MainActivity, friends, g?.let { "Want to play ${it.title} (${it.system.label})?" }) },
        GuideTab("Game", "gamepad") {
            if (g == null) { note("Choose a game in your library first."); return@GuideTab }
            header(g)
            row(MenuItem("Play", null, "play") { closeGuide(); play(g) })
            for (s in saves[g.file].orEmpty()) row(MenuItem("Continue", s.label, "save") { closeGuide(); play(s.game, s.slot) })
            if (shown.size > 1) row(MenuItem("Surprise me", null, "shuffle") { closeGuide(); shuffle() })
        }, GuideTab("Share", "camera") { sharePage(this@MainActivity) { closeGuide() } }, GuideTab("Account", "person", live = true, alert = { NetHub.requests > 0 }, picture = { Pfp.mine(this@MainActivity) }) {
            accountPage(this@MainActivity, friends)
            row(MenuItem("All settings", null, "gear") { closeGuide(); settings(controller = true) })
            row(MenuItem("Controls", null, "remap") { closeGuide(); controlsMenu() })
        })
        val v = PauseGuide(this, false, tabs, tabs.indexOfFirst { it.name == page }) { closeGuide() }
        guide = v
        // Lying down, the guide shows its own large clock in place of Android's bar.
        guideBars()
        root.addView(v, FrameLayout.LayoutParams(-1, -1))
        Frost.take(this) { f -> if (guide === v) v.behind(f, null) }
    }

    private fun guideBars() {
        if (guide != null && Build.VERSION.SDK_INT >= 30 && resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) window.hideBars()
    }

    // Android brings its bar back when another window was in front.
    override fun onWindowFocusChanged(focus: Boolean) { super.onWindowFocusChanged(focus); if (focus) guideBars() }

    private fun closeGuide(now: Boolean = false) {
        val v = guide ?: return
        guide = null
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.show(android.view.WindowInsets.Type.systemBars())
        v.leave(now) { (v.parent as? ViewGroup)?.removeView(v) }
    }

    private var panel: SettingsView? = null
    private lateinit var root: FrameLayout

    /** Opens Settings, or closes them if they are open. [controller]: show the focus from the start. */
    private fun settings(controller: Boolean = false) {
        panel?.let { it.close(); return }
        val focus = currentFocus
        val two = lower != null
        val below = (0 until root.childCount).map(root::getChildAt)
        val view = SettingsView(this, categories(), controller || two || !window.decorView.isInTouchMode,
            // What is below need not be drawn, focused or read out.
            covered = { for (v in below) v.visibility = View.INVISIBLE },
            closing = { for (v in below) v.visibility = View.VISIBLE; (focus?.takeIf { it.isAttachedToWindow } ?: library as View).requestFocus() },
            closed = { root.removeView(panel); panel = null })
        panel = view
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    /**
     * Everything in Settings. A new system needs one more entry here. The rows that open a menu leave the panel as it is,
     * so the user comes back to it when the menu closes.
     */
    private fun categories() = listOf(
        SettingsCategory("controls", "Controls", "gamepad", 0xFFFF5C7A.toInt(), "Buttons and sticks", listOf(
            SettingsItem("buttons", "Change buttons", "remap", "Choose which button does what.") { controlsMenu() },
            SettingsItem("stick", "Left stick as D-pad", "pad", "Auto turns it on for games that need it.", { Controls.stickDpad(this).label }) {
                Controls.setStickDpad(this, Controls.Companion.StickDpad.entries.let { it[(Controls.stickDpad(this).ordinal + 1) % it.size] })
            },
            SettingsItem("homekey", "Home button opens the menu", "home", "For handhelds with a home button, such as the AYN Thor. Press it twice for your home screen.", { if (HomeKey.on(this)) "On" else "Off" }) { HomeKey.setUp(this) },
            SettingsItem("homekey2", "Android blocks the home button switch", "info", "What to do when it says \u201CRestricted setting\u201D.") { HomeKey.blocked(this) },
            SettingsItem("test", "Test buttons and sticks", "check") { testInput {} },
        )),
        SettingsCategory("picture", "Picture", "picture", 0xFFFF9A3D.toInt(), "Screen shape and sharpness", listOf(
            SettingsItem.toggle("wide", "Widescreen", "wide", "Fills the screen. Many games also show a wider view.", { Picture.wide(this) }, { Picture.setWide(this, it) }),
            SettingsItem.toggle("match", "Match screen resolution", "scale", "Draws N64 and PS2 games as sharp as your screen.", { Picture.match(this) }, { Picture.setMatch(this, it) }),
        )),
        SettingsCategory("drivers", "Graphics drivers", "driver", 0xFF2FD08F.toInt(), "Speed and fewer glitches", listOf(
            SettingsItem("driver", "Graphics driver", "driver", "For all systems except N64.", { driverLabel(null) }) { chooseDriver(null) },
            SettingsItem("driver-n64", "N64 graphics driver", "driver", null, { driverLabel(Sys.N64) }) { chooseDriver(Sys.N64) },
        )),
        SettingsCategory("ps2", "PlayStation 2", "disc", 0xFF4C86FF.toInt(), "BIOS from your own console", listOf(
            SettingsItem("bios", "PS2 BIOS", "chip", "Games need one to start.") { biosMenu() },
        )),
        SettingsCategory("switch", "Switch", "handheld", 0xFFFF5340.toInt(), "Keys, speed, picture and mods", listOf(
            SettingsItem("keys", "Keys and firmware", "chip", null, { if (Switch.hasKeys()) null else "Not set up" }) { Switch.second = false; switchMenu() },
            SettingsItem("options", "Switch settings", "gear", "Speed, resolution, accuracy and language.") { Switch.second = false; switchSettings() },
            SettingsItem("mods", "Mods", "folder", "Wide view, frame rate and more.") { Switch.second = false; modMenu() },
        )),
        SettingsCategory("switch2", "Switch 2", "handheld", 0xFFE0304E.toInt(), "Early test", listOf(
            SettingsItem("keys2", "Keys and firmware", "chip", "Separate from the ones for Switch.", { if (Switch.hasKeys(true)) null else "Not set up" }) { Switch.second = true; switchMenu() },
            SettingsItem("options2", "Switch 2 settings", "gear", "Speed, resolution, accuracy and language.") { Switch.second = true; switchSettings() },
        ).let { own -> if (Switch.available(this, true)) own else listOf(appItem(Sys.SWITCH2)) }),
        SettingsCategory("xbox", "Xbox", "disc", 0xFF3FB950.toInt(), "No BIOS needed", listOf(
            SettingsItem("options-xbox", "Xbox settings", "gear", "Resolution, accuracy, sound and language.") {
                XboxSettings(this) { title, items, note, at -> glassMenu(title, items, note, at) }.top()
            },
            SettingsItem("formats-xbox", "Games", "info", "Disc images of the first Xbox: .iso or .xiso."),
        )),
        SettingsCategory("others", "Xbox 360 and PS4", "link", 0xFF5B7CFA.toInt(), "Open in other apps", listOf(appItem(Sys.X360), appItem(Sys.PS4))),
        SettingsCategory("feel", "Sound and feel", "sound", 0xFFB07BFF.toInt(), "Taps and sounds of the menus", listOf(
            SettingsItem.toggle("sounds", "Interface sounds", "sound", null, { Feedback.sounds(this) }, { Feedback.setSounds(this, it) }),
            SettingsItem.toggle("haptics", "Interface haptics", "haptics", null, { Feedback.haptics(this) }, { Feedback.setHaptics(this, it); Feedback.give(Feedback.Kind.TAP) },
                { Feedback.hapticsState(this).takeIf { it != "On" && it != "Off" } }),
        )),
        SettingsCategory("library", "Library and iiSU", "shelf", 0xFF27BFE6.toInt(), "Cover flow and game folders", listOf(
            SettingsItem.toggle("flow", "Cover flow", "shelf", "Shows your games as covers to flick through while the screen is sideways.",
                { Picture.coverFlow(this, lower != null) }, { Picture.setCoverFlow(this, it); fit() }),
            SettingsItem("folder", "Add a game folder", "folder", "ROMs folders on this device and the SD card are found by themselves.") { pickFolder() },
            SettingsItem("iisu", "Add DualWield to iiSU", "link", "Then iiSU can start your games here.") { addToIisu() },
        )),
        SettingsCategory("updates", "Updates and reports", "download", 0xFF7CCB3F.toInt(), "New versions and help", listOf(
            SettingsItem("update", "Check for an update", "download", "New versions come from DualWield's page on GitHub.", { Update.version(this) }) { checkUpdate() },
            SettingsItem.toggle("auto", "Check automatically", "restart", null, { Update.auto(this) }, { Update.setAuto(this, it) }),
            SettingsItem("report", "Report a problem", "report", "Sends the log of your last game.") { reportMenu {} },
            SettingsItem.toggle("log", "Test log", "log", "Records buttons, sticks, screens, graphics driver and errors while you play. It includes the names of the games. " +
                "Nothing is sent unless you share it or send a report.", { Logs.on(this) }, { Logs.set(this, it) }),
            SettingsItem("share", "Share log", "share") { Logs.share(this) },
            SettingsItem("clear", "Delete logs", "bin", null, { Logs.games().size.let { if (it == 0) "None" else "$it" } }) { Logs.clear() },
        )),
        SettingsCategory("about", "About", "info", 0xFF93A0BC.toInt(), "DualWield ${Update.version(this)}", listOf(
            SettingsItem("version", "Version", "info", null, { Update.version(this) }),
            SettingsItem("licenses", "Licenses", "log", "The free software DualWield is made of.") {
                message("Licenses", "DualWield is free software under the GNU AGPL v3.\n\nCores: melonDS DS (GPLv3), mGBA (MPL 2.0), gpSP (GPLv2), " +
                    "Mupen64Plus-Next with ParaLLEl-RDP (GPLv2 and others), ARMSX2 / PCSX2 (GPLv3), Eden (GPLv3), Eglantine (GPLv3), hakuX-lr (GPLv3) with FEX (MIT).\n" +
                    "Graphics: Mesa Turnip (MIT), libadrenotools (BSD 2-Clause).\nDualWield Network: iroh and other Rust crates (MIT, Apache 2.0 and similar).\nFont: Inter (SIL Open Font License 1.1).\nWidescreen codes: libretro-database (CC BY-SA 4.0).")
            },
        )),
    )

    /** A system whose games open in an app of its own. */
    private fun appItem(s: Sys): SettingsItem {
        val app = External.apps.getValue(s)
        return SettingsItem("app-${s.id}", app.name, "link", "Plays ${s.label} games. Tap to see it in the Store.", { if (External.installed(this, s) != null) "Installed" else "Not installed" }) {
            showApp(s)
        }
    }

    private fun biosMenu() {
        if (!Store.hasAccess(this)) { requestAccess(); return }
        thread {
            val all = Bios.installed()
            val current = Bios.selected(this, all)
            runOnUiThread {
                if (!isFinishing) glassMenu("PS2 BIOS", all.map { b ->
                    MenuItem(b.label, b.date, if (b === current) "check" else null) { Bios.select(this, b.name); biosMenu() }
                } + MenuItem("Add a BIOS", ".bin, .zip or .7z", "folder") { pickFile(REQ_BIOS) },
                    if (all.isEmpty()) "No BIOS yet. Use one dumped from your own console." else "Games start with the one that is ticked.")
            }
        }
    }

    private fun switchMenu() {
        if (!Store.hasAccess(this)) { requestAccess(); return }
        val files = Switch.firmwareFiles()
        glassMenu(if (Switch.second) "Switch 2 keys and firmware" else "Switch keys and firmware", listOf(
            MenuItem("Keys", if (Switch.hasKeys()) "Added" else "Missing", "chip") { pickFile(REQ_SWITCH) },
            MenuItem("Firmware", if (files > 0) "Added" else "Only some games need it", "chip") { pickFile(REQ_SWITCH) },
        ), "Use the ones dumped from your own console: prod.keys, or a .zip with keys or firmware.")
    }

    private fun switchSettings() = SwitchSettings.Menu(this, { title, items, note, at -> glassMenu(title, items, note, at) }, {}) { _, _ -> }.top()

    /** Off the main thread: mods with many files take a moment. */
    private fun modMenu(selected: Int = 0) {
        if (!Store.hasAccess(this)) { requestAccess(); return }
        thread {
            val names = SwitchMods.games()
            val all = SwitchMods.list()
            runOnUiThread { if (!isFinishing) glassMenu("Switch mods", all.mapIndexed { i, m ->
                MenuItem("${m.name}\n${names[m.id] ?: m.id}", if (m.enabled) "On" else "Off", if (m.enabled) "check" else null) { modItem(m, i) }
            } + MenuItem("Add a mod", ".zip, .pchtxt or .ips", "folder") { pickFile(REQ_MOD) },
                "Wide view, frame rate and other mods. A mod must fit the game's version. Changes apply the next time the game starts.", selected) }
        }
    }

    private fun modItem(m: SwitchMods.Mod, at: Int) = glassMenu(m.name, listOf(
        MenuItem(if (m.enabled) "Turn off" else "Turn on", null, "check") { modWork(at) { SwitchMods.toggle(m) } },
        MenuItem("Delete", null, "quit") { glassMessage("Delete this mod?", m.name, "Delete", "Cancel", onCancel = { modMenu(at) }) { modWork(0) { SwitchMods.remove(m) } } },
        MenuItem("Back", null, null) { modMenu(at) },
    ))

    private fun modWork(at: Int, work: () -> Unit) = thread {
        val e = runCatching(work).exceptionOrNull()
        runOnUiThread { if (e != null) message("That did not work", e.message ?: "Unknown error") else modMenu(at) }
    }

    /** The file does not name its game, so the user picks one that was started before. */
    private fun chooseModGame(file: File) {
        val games = SwitchMods.games().toList().sortedBy { it.second }
        if (games.isEmpty()) { message("Which game?", "The file does not say which game it is for. Start the game once, then add the mod again."); return }
        if (!isFinishing) glassMenu("Which game is it for?", games.map { (id, name) -> MenuItem(name, null, null) { installMod(file, id) } })
    }

    private fun installMod(file: File, id: String) {
        thread {
            val done = runCatching { SwitchMods.install(file, id) }
            file.delete()
            runOnUiThread { done.onSuccess { Toast.makeText(this, it, Toast.LENGTH_LONG).show(); modMenu() }.onFailure { message("That did not work", it.message ?: "Unknown error") } }
        }
    }

    /** The archive holds several: let the user pick instead of copying them all. */
    private fun chooseBios(file: File, found: List<Bios.Image>) {
        if (isFinishing) return
        glassMenu("Choose a BIOS", found.map { b ->
            MenuItem(b.label, b.date, "chip") {
                thread {
                    val error = runCatching { Bios.install(this, file, b) }.exceptionOrNull()
                    file.parentFile?.deleteRecursively()
                    runOnUiThread { if (error != null) message("That did not work", error.message ?: "Unknown error") else biosMenu() }
                }
            }
        }, "Pick the one that matches your console and the region of your games.")
    }

    private fun addToIisu() {
        if (!Store.hasAccess(this)) {
            iisuPending = true
            glassMessage("iiSU", "DualWield needs file access to add itself to iiSU's emulator list. Turn it on in the next screen, then come back.",
                "Continue", "Cancel", onCancel = { iisuPending = false }) { requestAccess() }
            return
        }
        thread { val m = Iisu.install(this); runOnUiThread { message("iiSU", m) } }
    }

    private fun driverLabel(s: Sys?) = when (val id = Driver.selected(this, s)) {
        Driver.TURNIP -> "Mesa Turnip 26.0"
        Driver.TURNIP_N64 -> "Mesa Turnip T30"
        else -> Driver.name(this, id) ?: "System driver"
    }

    private var driverFor: Sys? = null

    private fun chooseDriver(s: Sys?) {
        val now = Driver.selected(this, s)
        fun item(label: String, id: String, note: String? = null) =
            MenuItem(label, note, if (id == now) "check" else null) { Driver.select(this, id, s) }
        val items = mutableListOf<MenuItem>()
        if (Driver.isAdreno()) {
            items += if (s == Sys.N64) item("Mesa Turnip T30", Driver.TURNIP_N64, "Recommended") else item("Mesa Turnip 26.0", Driver.TURNIP, "Recommended")
            items += item("System driver", Driver.SYSTEM, if (s == Sys.N64) "CPU drawing, slower" else null)
        } else items += item("System driver", Driver.SYSTEM, "Recommended")
        Driver.name(this, Driver.CUSTOM)?.let { items += item(it, Driver.CUSTOM) }
        val vr = Driver.isPowerVr()
        if (vr && Build.VERSION.SDK_INT >= Driver.POWERVR_SDK) for (d in Driver.POWERVR) {
            items += if (Driver.isInstalled(this, d.id)) item(d.name, d.id, d.note)
            else MenuItem(d.name, "${d.note}, ${d.size / 1_000_000} MB", "download") { downloadDriver(d, s) }
        }
        items += MenuItem("Install a driver package", ".zip", "folder") {
            driverFor = s; pickFile(REQ_DRIVER)
        }
        glassMenu(if (s == null) "Graphics driver" else "N64 graphics driver", items, Native.gpuName().ifEmpty { "Unknown GPU" } +
            if (!vr) "" else if (Build.VERSION.SDK_INT >= Driver.POWERVR_SDK) ". FreePVR is an experimental open source driver by FreeSilicon. Tap one to download and use it. If a game crashes with it, that system goes back to the system driver."
            else ". The experimental FreePVR drivers need Android 15 or newer.")
    }

    private var downloading = false

    private fun downloadDriver(d: Driver.Online, s: Sys?) {
        if (downloading) return
        downloading = true
        val app = applicationContext
        val toast = Toast.makeText(app, "Downloading ${d.name}", Toast.LENGTH_LONG).apply { show() }
        thread {
            var shown = 0
            val error = runCatching {
                Driver.download(app, d) { if (it >= shown + 25) { shown = it; runOnUiThread { toast.setText("Downloading ${d.name}: $it%"); toast.show() } } }
                Driver.select(app, d.id, s)
            }.exceptionOrNull()
            runOnUiThread {
                downloading = false
                toast.cancel()
                if (error != null) message("That did not work", error.message ?: "Unknown error")
                else { refresh(); message(d.name, "The driver is installed and in use. Games use it from their next start.") }
            }
        }
    }

    // ------------------------------------------------------------ update

    private fun checkUpdate() {
        val toast = Toast.makeText(applicationContext, "Checking for an update", Toast.LENGTH_SHORT).apply { show() }
        thread {
            val r = runCatching { Update.find(this) }
            runOnUiThread {
                toast.cancel()
                r.onSuccess { if (it == null) message("No update", "Version ${Update.version(this)} is the newest one.") else offer(it, "Cancel") {} }
                    .onFailure { message("That did not work", it.message ?: "Unknown error") }
            }
        }
    }

    private fun offer(r: Update.Release, no: String, onNo: () -> Unit) {
        if (isFinishing) return
        glassMessage("DualWield ${r.version} is ready", "The download is ${r.size / 1_000_000} MB. Saves and settings stay. DualWield closes when the update is installed. Open it again after that." +
            if (Update.mayInstall(this)) "" else "\n\nAndroid asks once whether DualWield may install apps. Allow it, then come back here.", "Update", no, onCancel = onNo) { startUpdate(r) }
    }

    private var waiting: Update.Release? = null
    private var updating = false

    private fun startUpdate(r: Update.Release) {
        if (updating) return
        if (!Update.mayInstall(this)) {
            waiting = r
            startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")), REQ_SOURCE)
            return
        }
        updating = true
        val app = applicationContext
        val toast = Toast.makeText(app, "Downloading DualWield ${r.version}", Toast.LENGTH_LONG).apply { show() }
        Update.failed = { why -> runOnUiThread { message("The update was not installed", why) } }
        thread {
            var shown = 0
            val error = runCatching {
                val file = Update.download(app, r) { if (it >= shown + 10) { shown = it; runOnUiThread { toast.setText("Downloading DualWield ${r.version}: $it%"); toast.show() } } }
                check(!Update.isGameOpen(app)) { "A game is still open. Quit it first, then update again. The download is kept." }
                runOnUiThread { toast.setText("Installing DualWield ${r.version}"); toast.show() }
                Update.install(app, file, r)
            }.exceptionOrNull()
            runOnUiThread { updating = false; if (error != null) { toast.cancel(); message("The update was not installed", error.message ?: "Unknown error") } }
        }
    }

    private fun message(title: String, text: String) {
        if (!isFinishing) glassMessage(title, text)
    }

    private fun requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val app = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            runCatching { startActivity(app) }.onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        } else requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
    }

    private fun pickFolder() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
    private fun pickFile(req: Int) =
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), req)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        if (req == REQ_SOURCE) {
            val r = waiting ?: return
            waiting = null
            if (Update.mayInstall(this)) startUpdate(r)
            else message("Not allowed yet", "Without that permission Android does not let DualWield install its update. You can allow it at the next try.")
            return
        }
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        thread {
            val error = runCatching {
                when (req) {
                    REQ_FOLDER -> {
                        val (vol, rel) = (DocumentsContract.getTreeDocumentId(uri) + ":").split(":")
                        val dir = File(if (vol == "primary") android.os.Environment.getExternalStorageDirectory() else File("/storage/$vol"), rel)
                        check(dir.canRead()) { "DualWield cannot read that folder." }
                        Store.prefs(this).edit().putStringSet("folders", Store.extraFolders(this) + dir.path).commit()
                    }
                    REQ_BIOS -> {
                        val dir = File(cacheDir, "bios").apply { deleteRecursively(); mkdirs() }
                        val file = File(dir, File(Store.displayName(this, uri) ?: "bios.bin").name)
                        contentResolver.openInputStream(uri)!!.use { i -> file.outputStream().use { i.copyTo(it) } }
                        val found = Bios.find(file)
                        check(found.isNotEmpty()) { "There is no PS2 BIOS in that file. DualWield accepts a BIOS file, or a .zip or .7z that contains one." }
                        if (found.size == 1) { Bios.install(this, file, found[0]); dir.deleteRecursively() }
                        else runOnUiThread { chooseBios(file, found) }
                    }
                    REQ_SWITCH -> {
                        val dir = File(cacheDir, "switch").apply { deleteRecursively(); mkdirs() }
                        val file = File(dir, File(Store.displayName(this, uri) ?: "prod.keys").name)
                        try {
                            contentResolver.openInputStream(uri)!!.use { i -> file.outputStream().use { i.copyTo(it) } }
                            val done = Switch.install(file)
                            runOnUiThread { message("Switch", done) }
                        } finally { dir.deleteRecursively() }
                    }
                    REQ_MOD -> {
                        val dir = File(cacheDir, "mod").apply { deleteRecursively(); mkdirs() }
                        val file = File(dir, File(Store.displayName(this, uri) ?: "mod.zip").name)
                        contentResolver.openInputStream(uri)!!.use { i -> file.outputStream().use { i.copyTo(it) } }
                        val id = SwitchMods.findId(file)
                        runOnUiThread { if (id != null) installMod(file, id) else chooseModGame(file) }
                    }
                    REQ_DRIVER -> {
                        contentResolver.openInputStream(uri)!!.use { Driver.install(this, Driver.CUSTOM, it) }
                        Driver.select(this, Driver.CUSTOM, driverFor)
                    }
                }
            }.exceptionOrNull()
            runOnUiThread { if (error != null) message("That did not work", error.message ?: "Unknown error") else refresh() }
        }
    }

    private companion object { const val REQ_FOLDER = 10; const val REQ_BIOS = 11; const val REQ_DRIVER = 12; const val REQ_SWITCH = 13; const val REQ_MOD = 14; const val REQ_SOURCE = 15 }
}

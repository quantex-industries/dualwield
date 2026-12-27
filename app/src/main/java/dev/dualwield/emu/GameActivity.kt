package dev.dualwield.emu

import android.app.Activity
import android.app.AlertDialog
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
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.io.File
import kotlin.concurrent.thread

class GameActivity : Activity() {
    private lateinit var sys: Sys
    private lateinit var rom: File
    private lateinit var view: SurfaceView
    private val ui = Handler(Looper.getMainLooper())
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var bottom: BottomScreen? = null
    private var swap = false
    private var fast = false
    private var slot = 1
    private var menuOpen = false
    private var resumed = false
    private var closing = false
    private var labelButtons = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val path = intent.getStringExtra("path")
        if (path == null) { finish(); return }
        rom = File(path)
        sys = Sys.valueOf(intent.getStringExtra("system")!!)
        val p = Store.prefs(this)
        swap = p.getBoolean("swap_${sys.id}", false)
        labelButtons = p.getBoolean("labels", false)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = SurfaceView(this).apply {
            holder.setFormat(PixelFormat.RGBX_8888)
            holder.addCallback(SurfaceLink(0))
            setOnTouchListener { _, e -> touch(0, e) }
        }
        setContentView(FrameLayout(this).apply { setBackgroundColor(Color.BLACK); addView(view) })
        hideBars()

        val filter = IntentFilter(ACTION_STOP)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stopReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(stopReceiver, filter, "$packageName.NONE", null)
        displays.registerDisplayListener(displayListener, ui)
        applyDisplay()
        thread { runCatching { boot() }.onFailure { onNativeEvent(EV_FATAL, it.message ?: "The game could not be started.") } }
    }

    /** Off the main thread: unzipping and driver installation can take a moment. */
    private fun boot() {
        Store.prepareFolders()
        if (sys == Sys.PS2) Store.installPs2Resources(this)
        val game = Store.unpack(this, rom, sys)
        val name = rom.nameWithoutExtension
        val sram = File(Store.saves(sys), "$name.srm")
        // First run: pick up an existing battery save stored next to the game.
        if (!sram.exists() && sys != Sys.PS2) listOf("sav", "srm").map { File(rom.parentFile, "$name.$it") }
            .firstOrNull { it.isFile }?.copyTo(sram)

        val p = Store.prefs(this)
        if (p.getBoolean("driver_trial", false)) {
            // The previous start with a custom driver never reached a stable picture.
            Driver.select(this, Driver.SYSTEM)
            p.edit().putBoolean("driver_trial", false).commit()
            onNativeEvent(EV_MESSAGE, "The last start crashed, so DualWield switched to the system graphics driver.")
        }
        val (driverDir, driverName) = Driver.resolve(this)
        if (driverName.isNotEmpty()) Store.prefs(this).edit().putBoolean("driver_trial", true).commit()

        val options = LinkedHashMap(sys.defaults)
        for ((k, v) in p.all) if (k.startsWith("opt_${sys.id}/")) options[k.substringAfter('/')] = v.toString()
        val libs = applicationInfo.nativeLibraryDir
        Native.start(this, sys.ordinal, arrayOf(
            "$libs/libcore_${sys.core}.so", game.path, Store.system.path, Store.saves(sys).path, sram.path,
            "$libs/", driverDir, driverName,
        ), options.flatMap { listOf(it.key, it.value) }.toTypedArray())
    }

    private inner class SurfaceLink(val index: Int) : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) {}
        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = Native.setSurface(index, h.surface)
        override fun surfaceDestroyed(h: SurfaceHolder) = Native.setSurface(index, null)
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
            else displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull { it.displayId != mine }
        if (target?.displayId == bottom?.display?.displayId) return
        bottom?.dismiss()
        bottom = null
        if (target != null) bottom = runCatching { BottomScreen(target).also { it.show() } }.getOrNull()
    }

    private inner class BottomScreen(display: Display) : Presentation(this, display) {
        private lateinit var surface: SurfaceView
        private lateinit var panel: View
        private lateinit var status: TextView
        private var fastButton: View? = null

        override fun onCreate(state: Bundle?) {
            super.onCreate(state)
            window!!.apply {
                // Touch works, but the controller stays with the game on the main screen.
                addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                decorView.setBackgroundColor(Color.BLACK)
                decorView.setPadding(0, 0, 0, 0)
            }
            surface = SurfaceView(context).apply {
                holder.setFormat(PixelFormat.RGBX_8888)
                holder.addCallback(SurfaceLink(1))
                setOnTouchListener { _, e -> touch(1, e) }
            }
            panel = buildPanel(context)
            setContentView(FrameLayout(context).apply { setBackgroundColor(Color.BLACK); addView(surface); addView(panel) })
            setCancelable(false)
            hideBars(window!!)
            refresh()
            tick()
        }

        fun refresh() {
            val game = sys == Sys.NDS || swap
            surface.visibility = if (game) View.VISIBLE else View.GONE
            panel.visibility = if (game) View.GONE else View.VISIBLE
            fastButton?.isSelected = fast
        }

        private fun tick() {
            if (!isShowing && bottom !== this && bottom != null) return
            status.text = "%.0f fps   ·   Slot %d".format(Native.fps(), slot)
            if (!closing) ui.postDelayed({ if (bottom === this) tick() }, 1000)
        }

        private fun buildPanel(c: Context) = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(c.dp(24), c.dp(24), c.dp(24), c.dp(24))
            addView(TextView(c).apply {
                text = rom.nameWithoutExtension; textSize = 20f; gravity = Gravity.CENTER; maxLines = 2
                setTextColor(Color.WHITE)
            })
            status = TextView(c).apply { textSize = 14f; gravity = Gravity.CENTER; setTextColor(MUTED); setPadding(0, c.dp(4), 0, c.dp(16)) }
            addView(status)
            fun row(vararg v: View) = addView(LinearLayout(c).apply {
                v.forEach { addView(it, LinearLayout.LayoutParams(0, c.dp(64), 1f).apply { setMargins(c.dp(6), c.dp(6), c.dp(6), c.dp(6)) }) }
            })
            row(c.pill("Save state") { saveState() }, c.pill("Load state") { loadState() })
            row(c.pill("Next slot") { slot = slot % 5 + 1; status.text = "Slot $slot" },
                c.pill("Fast forward") { toggleFast() }.also { fastButton = it })
            row(c.pill("Swap screens") { toggleSwap() }, c.pill("Menu") { showMenu() })
        }
    }

    // ------------------------------------------------------------ actions

    private fun applyDisplay() {
        val p = Store.prefs(this)
        Native.setDisplay(p.getInt("filter", 0), p.getBoolean("integer", false), swap)
    }

    private fun toggleSwap() {
        swap = !swap
        Store.prefs(this).edit().putBoolean("swap_${sys.id}", swap).commit()
        applyDisplay()
        bottom?.refresh()
    }

    private fun toggleFast() { fast = !fast; Native.setFastForward(fast); bottom?.refresh() }
    private fun stateFile() = File(Store.states(sys), "${rom.nameWithoutExtension}.state$slot").path
    private fun saveState() = Native.saveState(stateFile())
    private fun loadState() = Native.loadState(stateFile())

    private fun showMenu() {
        if (menuOpen || closing) return
        val filters = arrayOf("Sharp", "Smooth", "Pixel exact")
        val filter = Store.prefs(this).getInt("filter", 0)
        val integer = Store.prefs(this).getBoolean("integer", false)
        val items = mutableListOf<Pair<String, () -> Unit>>(
            "Resume" to {},
            "Save state (slot $slot)" to ::saveState,
            "Load state (slot $slot)" to ::loadState,
            "Change slot" to { slot = slot % 5 + 1; reopen() },
            (if (fast) "Normal speed" else "Fast forward") to ::toggleFast,
        )
        if (bottom != null) items += "Swap screens" to ::toggleSwap
        items += "Picture: ${filters[filter]}" to {
            Store.prefs(this).edit().putInt("filter", (filter + 1) % 3).commit(); applyDisplay(); reopen()
        }
        if (sys == Sys.NDS || sys == Sys.GBA) items += "Whole-number scaling: ${if (integer) "on" else "off"}" to {
            Store.prefs(this).edit().putBoolean("integer", !integer).commit(); applyDisplay(); reopen()
        }
        items += "${sys.label} settings" to ::showOptions
        items += "Restart game" to { Native.reset() }
        items += "Quit game" to { shutdown() }
        dialog(rom.nameWithoutExtension, items.map { it.first }) { items[it].second() }
    }

    private fun reopen() { ui.post { showMenu() } }

    private fun showOptions() {
        val all = JSONArray(Native.options())
        val rows = (0 until all.length()).map { all.getJSONObject(it) }
        fun label(o: org.json.JSONObject): String {
            val v = o.getJSONArray("values")
            val cur = (0 until v.length()).map { v.getJSONArray(it) }.firstOrNull { it.getString(0) == o.getString("value") }
            return "${o.getString("label")}: ${cur?.getString(1) ?: o.getString("value")}"
        }
        ui.post { dialog("${sys.label} settings", rows.map(::label)) { i ->
            val o = rows[i]
            val v = o.getJSONArray("values")
            ui.post { dialog(o.getString("label"), (0 until v.length()).map { v.getJSONArray(it).getString(1) }) { k ->
                val value = v.getJSONArray(k).getString(0)
                Native.setOption(o.getString("key"), value)
                Store.prefs(this).edit().putString("opt_${sys.id}/${o.getString("key")}", value).commit()
                if (o.getString("label").contains("restart", true)) toast("Applies the next time you start the game")
                showOptions()
            } }
        } }
    }

    private fun dialog(title: String, items: List<String>, pick: (Int) -> Unit) {
        menuOpen = true
        updatePause()
        AlertDialog.Builder(this).setTitle(title)
            .setItems(items.toTypedArray()) { _, i -> pick(i) }
            .setOnDismissListener { menuOpen = false; ui.post { updatePause(); hideBars() } }
            .show()
    }

    private fun updatePause() {
        val pause = !resumed || menuOpen
        if (pause) releaseInput()
        Native.setPaused(pause)
    }

    // ------------------------------------------------------------ input

    private fun touch(window: Int, e: MotionEvent): Boolean {
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> 0
            MotionEvent.ACTION_MOVE -> 1
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 2
            else -> return true
        }
        Native.touch(window, e.x, e.y, action)
        return true
    }

    private fun button(code: Int): Int = when (code) {
        // RetroPad ids: B0 Y1 Select2 Start3 Up4 Down5 Left6 Right7 A8 X9 L10 R11 L2 12 R2 13 L3 14 R3 15.
        // By default buttons map by position (Android's A is the bottom button).
        KeyEvent.KEYCODE_BUTTON_A -> if (labelButtons) 8 else 0
        KeyEvent.KEYCODE_BUTTON_B -> if (labelButtons) 0 else 8
        KeyEvent.KEYCODE_BUTTON_X -> if (labelButtons) 9 else 1
        KeyEvent.KEYCODE_BUTTON_Y -> if (labelButtons) 1 else 9
        KeyEvent.KEYCODE_BUTTON_SELECT -> 2
        KeyEvent.KEYCODE_BUTTON_START -> 3
        KeyEvent.KEYCODE_DPAD_UP -> 4
        KeyEvent.KEYCODE_DPAD_DOWN -> 5
        KeyEvent.KEYCODE_DPAD_LEFT -> 6
        KeyEvent.KEYCODE_DPAD_RIGHT -> 7
        KeyEvent.KEYCODE_BUTTON_L1 -> 10
        KeyEvent.KEYCODE_BUTTON_R1 -> 11
        KeyEvent.KEYCODE_BUTTON_L2 -> 12
        KeyEvent.KEYCODE_BUTTON_R2 -> 13
        KeyEvent.KEYCODE_BUTTON_THUMBL -> 14
        KeyEvent.KEYCODE_BUTTON_THUMBR -> 15
        else -> -1
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_BACK || e.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) showMenu()
            return true
        }
        val id = button(e.keyCode)
        if (id < 0) return super.dispatchKeyEvent(e)
        if (e.repeatCount == 0) Native.setButton(id, e.action == KeyEvent.ACTION_DOWN)
        return true
    }

    private val held = BooleanArray(16)  // digital buttons currently driven by an axis
    private fun axisButton(id: Int, down: Boolean) {
        if (held[id] != down) { held[id] = down; Native.setButton(id, down) }
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_JOYSTICK) || e.action != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(e)
        fun axis(a: Int): Float {
            val flat = e.device?.getMotionRange(a, e.source)?.flat ?: 0.05f
            return e.getAxisValue(a).let { if (kotlin.math.abs(it) <= flat) 0f else it }
        }
        Native.setAxis(0, axis(MotionEvent.AXIS_X))
        Native.setAxis(1, axis(MotionEvent.AXIS_Y))
        Native.setAxis(2, axis(MotionEvent.AXIS_Z))
        Native.setAxis(3, axis(MotionEvent.AXIS_RZ))
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
        axisButton(4, hy < -0.5f); axisButton(5, hy > 0.5f)
        axisButton(6, hx < -0.5f); axisButton(7, hx > 0.5f)
        axisButton(12, maxOf(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)) > 0.4f)
        axisButton(13, maxOf(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS)) > 0.4f)
        return true
    }

    private fun releaseInput() {
        for (i in 0 until 16) { held[i] = false; Native.setButton(i, false) }
        for (i in 0 until 4) Native.setAxis(i, 0f)
        Native.touch(0, 0f, 0f, 2)
    }

    // ------------------------------------------------------------ native events

    /** Called from native threads. */
    fun onNativeEvent(type: Int, text: String) {
        if (type == EV_RUNNING) Store.prefs(this).edit().putBoolean("driver_trial", false).commit()
        ui.post {
            when (type) {
                EV_MESSAGE -> toast(text)
                EV_CORE_EXIT -> shutdown()
                EV_RUMBLE -> rumble(text.toIntOrNull() ?: 0)
                EV_FATAL -> {
                    Store.prefs(this).edit().putBoolean("driver_trial", false).commit()
                    if (!isFinishing) AlertDialog.Builder(this).setTitle("Cannot start this game").setMessage(text)
                        .setPositiveButton("Close") { _, _ -> shutdown() }.setOnCancelListener { shutdown() }.show()
                }
            }
        }
    }

    private fun rumble(amp: Int) {
        @Suppress("DEPRECATION") val v = getSystemService(VIBRATOR_SERVICE) as? Vibrator ?: return
        if (amp <= 0 || !resumed) v.cancel()
        else v.vibrate(VibrationEffect.createOneShot(1000, if (v.hasAmplitudeControl()) amp.coerceIn(1, 255) else VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun toast(s: String) { if (s.isNotBlank()) Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    // ------------------------------------------------------------ lifecycle

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = shutdown()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        hideBars()
        syncBottom()
        updatePause()
    }

    override fun onPause() {
        resumed = false
        updatePause()  // also writes the save file
        super.onPause()
    }

    override fun onStop() {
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
        Store.prefs(this).edit().putBoolean("driver_trial", false).commit()
        bottom?.dismiss()
        bottom = null
        thread {
            Native.stop(6000)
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
            if (!closing) { Native.stop(3000); Process.killProcess(Process.myPid()) }
        }
        super.onDestroy()
    }

    private fun hideBars(w: android.view.Window = window) {
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false)
            w.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else @Suppress("DEPRECATION") {
            w.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    companion object {
        const val ACTION_STOP = "dev.dualwield.emu.STOP"
        const val EV_MESSAGE = 0
        const val EV_FATAL = 1
        const val EV_RUNNING = 2
        const val EV_CORE_EXIT = 3
        const val EV_RUMBLE = 4
    }
}

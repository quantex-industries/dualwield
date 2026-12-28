package dev.dualwield.emu

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One button layout for every system. Physical inputs are written as "k96" (key code) or "a0+" / "a0-"
 * (axis and direction), so any button can drive a stick direction and the other way round.
 */
class Controls private constructor(private val map: MutableMap<Target, List<String>>) {
    /** [pad] is the RetroPad button id; [axis] is the emulated stick axis with its direction. */
    enum class Target(val label: String, val pad: Int = -1, val axis: Int = -1, val sign: Int = 0) {
        A("A  (PS2 Circle)", 8), B("B  (PS2 Cross)", 0), X("X  (PS2 Triangle)", 9), Y("Y  (PS2 Square)", 1),
        UP("D-pad up", 4), DOWN("D-pad down", 5), LEFT("D-pad left", 6), RIGHT("D-pad right", 7),
        L1("L  (L1)", 10), R1("R  (R1)", 11), L2("L2  (N64 Z)", 12), R2("R2", 13), L3("L3", 14), R3("R3", 15),
        START("Start", 3), SELECT("Select", 2),
        LS_UP("Left stick up", axis = 1, sign = -1), LS_DOWN("Left stick down", axis = 1, sign = 1),
        LS_LEFT("Left stick left", axis = 0, sign = -1), LS_RIGHT("Left stick right", axis = 0, sign = 1),
        RS_UP("Right stick up", axis = 3, sign = -1), RS_DOWN("Right stick down", axis = 3, sign = 1),
        RS_LEFT("Right stick left", axis = 2, sign = -1), RS_RIGHT("Right stick right", axis = 2, sign = 1),
        MENU("Open menu"), FAST("Fast forward"), SAVE("Save state"), LOAD("Load state"),
    }

    fun inputs(t: Target) = map[t].orEmpty()
    fun describe(t: Target) = inputs(t).firstOrNull()?.let(::inputName) ?: "Not set"

    /**
     * Gives [t] this input. If a similar action had it, the two trade places so nothing is lost. A stick and a button
     * share it instead: trading would take the analog stick away from the game, which then only sees the D-pad.
     */
    fun assign(t: Target, input: String) {
        // Two sticks change places as a whole. Trading single directions would leave both sticks half mapped.
        if (t.axis >= 0 && input in STICK_INPUTS && Target.entries.any { it.axis >= 0 && it.axis / 2 != t.axis / 2 && input in inputs(it) }) {
            for (l in Target.entries.filter { it.axis in 0..1 }) {
                val r = Target.entries.first { it.axis == l.axis + 2 && it.sign == l.sign }
                val old = inputs(l); map[l] = inputs(r); map[r] = old
            }
            if (input in inputs(t)) return
        }
        val owners = Target.entries.filter { it != t && input in inputs(it) }
        val alike = owners.firstOrNull { (it.axis >= 0) == (t.axis >= 0) }
        when {
            // Choosing it again drops what was shared with other actions.
            input in inputs(t) -> map[t] = listOf(input) + inputs(t).filter { i -> i != input && Target.entries.none { it != t && i in inputs(it) } }
            alike != null -> { val old = inputs(t); map[t] = inputs(alike); map[alike] = old }
            owners.isNotEmpty() -> map[t] = listOf(input) + inputs(t)
            else -> map[t] = listOf(input)
        }
    }

    /** Layouts from 0.1.3 and older may have traded a stick for a button. Gives the stick back; both inputs then do both. */
    private fun returnSticks(standard: Map<Target, List<String>>) {
        for (s in Target.entries.filter { it.axis >= 0 }) {
            val own = standard[s].orEmpty()
            if (inputs(s).any { it in STICK_INPUTS }) continue  // still on some stick
            val taker = Target.entries.firstOrNull { it.axis < 0 && inputs(it).any(own::contains) } ?: continue
            val traded = inputs(s)
            map[s] = own + traded
            map[taker] = (traded + inputs(taker)).distinct()
        }
    }

    /**
     * Until 0.1.4, giving one stick to the other traded single directions, so "up" and "down" could end up on different
     * axes. No one plays like that: both sticks go back to normal. Sticks that were swapped as a whole stay swapped.
     */
    private fun untangleSticks(standard: Map<Target, List<String>>) {
        val sticks = Target.entries.filter { it.axis >= 0 }
        val tangled = sticks.filter { it.sign < 0 }.any { neg ->
            val a = inputs(neg).filter { it in STICK_INPUTS }
            val b = inputs(sticks.first { it.axis == neg.axis && it.sign > 0 }).filter { it in STICK_INPUTS }
            a.isNotEmpty() && b.isNotEmpty() && a.none { i -> b.any { it.dropLast(1) == i.dropLast(1) && it != i } }
        }
        if (tangled) for (t in sticks) map[t] = standard[t].orEmpty()
    }

    fun swapFaceButtons() {
        for ((p, q) in listOf(Target.A to Target.B, Target.X to Target.Y)) { val a = inputs(p); map[p] = inputs(q); map[q] = a }
    }

    fun save(c: Context) {
        val o = JSONObject()
        for (t in Target.entries) o.put(t.name, JSONArray(inputs(t)))
        Store.prefs(c).edit().putString(KEY, o.toString()).putBoolean(SHARED, true).putBoolean(WHOLE, true).commit()
    }

    companion object {
        private const val KEY = "controls"
        private const val SHARED = "controls_shared"  // saved since sticks and buttons share inputs
        private const val WHOLE = "controls_whole"    // saved since sticks change places as a whole
        private val DEFAULT_AXES = listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
            MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS, MotionEvent.AXIS_BRAKE)

        /** Whether the left stick also presses the D-pad. */
        enum class StickDpad(val label: String) { AUTO("Auto"), ON("On"), OFF("Off") }

        /** "stick_dpad" is the older on/off setting. */
        fun stickDpad(c: Context): StickDpad = Store.prefs(c).let { p ->
            StickDpad.entries.firstOrNull { it.name == p.getString("stick_dpad_mode", null) }
                ?: if (p.getBoolean("stick_dpad", false)) StickDpad.ON else StickDpad.AUTO
        }
        fun setStickDpad(c: Context, mode: StickDpad) { Store.prefs(c).edit().putString("stick_dpad_mode", mode.name).commit() }

        /** PS2 games whose menus only read the D-pad, and where the stick and the D-pad do the same in play. */
        private val DPAD_GAMES = Regex("budokai tenkaichi|sparking! (neo|meteor)", RegexOption.IGNORE_CASE)

        private fun gameKey(s: Sys, game: String) = "stick_dpad/${s.id}/$game"

        /**
         * What was chosen for this [game] (its file name) comes first, then the general setting.
         * Auto: DS and Game Boy consoles have no stick, so theirs moves the D-pad. N64 and PS2 get the real stick.
         */
        fun stickAsDpad(c: Context, s: Sys, game: String): Boolean {
            val p = Store.prefs(c)
            if (p.contains(gameKey(s, game))) return p.getBoolean(gameKey(s, game), false)
            return when (stickDpad(c)) {
                StickDpad.AUTO -> s == Sys.NDS || s == Sys.GBA || (s == Sys.PS2 && DPAD_GAMES.containsMatchIn(game))
                StickDpad.ON -> true
                StickDpad.OFF -> false
            }
        }
        fun setStickAsDpad(c: Context, s: Sys, game: String, on: Boolean) { Store.prefs(c).edit().putBoolean(gameKey(s, game), on).commit() }

        fun load(c: Context): Controls {
            val p = Store.prefs(c)
            val map = defaults(p.getBoolean("labels", false))
            p.getString(KEY, null)?.let { text ->
                runCatching {
                    val o = JSONObject(text)
                    for (t in Target.entries) o.optJSONArray(t.name)?.let { a -> map[t] = (0 until a.length()).map(a::getString) }
                }
            }
            return Controls(map).apply {
                if (p.contains(KEY) && !p.getBoolean(SHARED, false)) returnSticks(defaults(false))
                if (p.contains(KEY) && !p.getBoolean(WHOLE, false)) untangleSticks(defaults(false))
            }
        }

        fun reset(c: Context) { Store.prefs(c).edit().remove(KEY).remove("labels").commit() }

        private fun k(code: Int) = "k$code"

        /** Face buttons map by position: Android calls the bottom one A. [labels] is the old "match the letters" setting. */
        private fun defaults(labels: Boolean): MutableMap<Target, List<String>> {
            val (a, b) = KeyEvent.KEYCODE_BUTTON_A to KeyEvent.KEYCODE_BUTTON_B
            val (x, y) = KeyEvent.KEYCODE_BUTTON_X to KeyEvent.KEYCODE_BUTTON_Y
            return mutableMapOf(
                Target.A to listOf(k(if (labels) a else b)), Target.B to listOf(k(if (labels) b else a)),
                Target.X to listOf(k(if (labels) x else y)), Target.Y to listOf(k(if (labels) y else x)),
                Target.UP to listOf(k(KeyEvent.KEYCODE_DPAD_UP), "a16-"), Target.DOWN to listOf(k(KeyEvent.KEYCODE_DPAD_DOWN), "a16+"),
                Target.LEFT to listOf(k(KeyEvent.KEYCODE_DPAD_LEFT), "a15-"), Target.RIGHT to listOf(k(KeyEvent.KEYCODE_DPAD_RIGHT), "a15+"),
                Target.L1 to listOf(k(KeyEvent.KEYCODE_BUTTON_L1)), Target.R1 to listOf(k(KeyEvent.KEYCODE_BUTTON_R1)),
                Target.L2 to listOf(k(KeyEvent.KEYCODE_BUTTON_L2), "a17+", "a23+"), Target.R2 to listOf(k(KeyEvent.KEYCODE_BUTTON_R2), "a18+", "a22+"),
                Target.L3 to listOf(k(KeyEvent.KEYCODE_BUTTON_THUMBL)), Target.R3 to listOf(k(KeyEvent.KEYCODE_BUTTON_THUMBR)),
                Target.START to listOf(k(KeyEvent.KEYCODE_BUTTON_START)), Target.SELECT to listOf(k(KeyEvent.KEYCODE_BUTTON_SELECT)),
                Target.LS_UP to listOf("a1-"), Target.LS_DOWN to listOf("a1+"), Target.LS_LEFT to listOf("a0-"), Target.LS_RIGHT to listOf("a0+"),
                Target.RS_UP to listOf("a14-", "a13-"), Target.RS_DOWN to listOf("a14+", "a13+"),
                Target.RS_LEFT to listOf("a11-", "a12-"), Target.RS_RIGHT to listOf("a11+", "a12+"),
                Target.MENU to listOf(k(KeyEvent.KEYCODE_BUTTON_MODE)),
            )
        }

        /** Axes worth reading on this device. Pads without Z/RZ report the right stick as RX/RY; on others those are triggers. */
        fun axes(d: InputDevice?): List<Int> {
            val all = d?.motionRanges.orEmpty().filter { it.isFromSource(InputDevice.SOURCE_JOYSTICK) }.map { it.axis }.distinct()
            if (all.isEmpty()) return DEFAULT_AXES
            return if (MotionEvent.AXIS_Z in all && MotionEvent.AXIS_RZ in all) all - setOf(MotionEvent.AXIS_RX, MotionEvent.AXIS_RY) else all
        }

        fun value(e: MotionEvent, axis: Int): Float {
            val v = e.getAxisValue(axis)
            // Some drivers report a dead zone so large that only a full push would count.
            val flat = (e.device?.getMotionRange(axis, e.source)?.flat ?: 0.05f).coerceAtMost(0.15f)
            return if (abs(v) <= flat) 0f else v
        }

        fun inputName(input: String): String {
            val n = input.drop(1).trimEnd('+', '-').toInt()
            if (input[0] == 'k' && n in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT)
                return "D-pad " + listOf("up", "down", "left", "right")[n - KeyEvent.KEYCODE_DPAD_UP]
            if (input[0] == 'k') return KeyEvent.keyCodeToString(n).removePrefix("KEYCODE_").removePrefix("BUTTON_").lowercase()
                .split('_').joinToString(" ") { if (it.length <= 2) it.uppercase() else it.replaceFirstChar(Char::uppercase) }
                .replace("Thumbl", "L3").replace("Thumbr", "R3")
            val up = input.endsWith('-')
            return when (n) {
                MotionEvent.AXIS_X -> "Left stick " + if (up) "left" else "right"
                MotionEvent.AXIS_Y -> "Left stick " + if (up) "up" else "down"
                MotionEvent.AXIS_Z, MotionEvent.AXIS_RX -> "Right stick " + if (up) "left" else "right"
                MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY -> "Right stick " + if (up) "up" else "down"
                MotionEvent.AXIS_HAT_X -> "D-pad " + if (up) "left" else "right"
                MotionEvent.AXIS_HAT_Y -> "D-pad " + if (up) "up" else "down"
                MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE -> "L2 trigger"
                MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS -> "R2 trigger"
                else -> MotionEvent.axisToString(n).removePrefix("AXIS_") + input.last()
            }
        }
    }
}

/** Turns key and joystick events into emulated buttons, sticks and shortcuts. */
class InputMapper(private val engine: Engine, private val controls: Controls, private val stickAsDpad: Boolean, private val shortcut: (Controls.Target) -> Unit) {
    /** Per input device: handhelds can expose several, and one at rest must not cancel the stick of another. */
    private val devices = HashMap<Int, HashMap<String, Float>>()
    private val down = HashSet<Controls.Target>()
    private val used = Controls.Target.entries.flatMap(controls::inputs).toSet()

    private var logged = 0
    private var nextLog = 0L

    private fun device(id: Int): HashMap<String, Float> {
        if (id !in devices) devices.keys.removeAll { InputDevice.getDevice(it) == null }  // unplugged or reconnected
        return devices.getOrPut(id) { HashMap() }
    }

    fun key(e: KeyEvent): Boolean {
        val id = "k${e.keyCode}"
        if (Logs.active && e.repeatCount == 0) Logs.add("Key ${KeyEvent.keyCodeToString(e.keyCode)} ${if (e.action == KeyEvent.ACTION_DOWN) "down" else "up"} " +
            "from ${e.deviceId} -> ${Controls.Target.entries.filter { id in controls.inputs(it) }.joinToString().ifEmpty { "not mapped" }}")
        if (id !in used) return false
        if (e.repeatCount == 0) { device(e.deviceId)[id] = if (e.action == KeyEvent.ACTION_DOWN) 1f else 0f; update() }
        return true
    }

    fun motion(e: MotionEvent) {
        val level = device(e.deviceId)
        val axes = Controls.axes(e.device)
        for (a in axes) {
            val v = Controls.value(e, a)
            level["a$a+"] = maxOf(v, 0f)
            level["a$a-"] = maxOf(-v, 0f)
        }
        update()
        log(e, axes)
        trace(e, axes)
    }

    private val traced = HashMap<Int, List<Int>>()
    private var nextTrace = 0L

    /** For the test log: where the axes are, at most twice a second, and always when all of them come to rest. */
    private fun trace(e: MotionEvent, axes: List<Int>) {
        if (!Logs.active) return
        val steps = axes.map { (e.getAxisValue(it) * 2).roundToInt() }
        val now = SystemClock.uptimeMillis()
        if (traced[e.deviceId] == steps || (now < nextTrace && steps.any { it != 0 })) return
        traced[e.deviceId] = steps
        nextTrace = now + 500
        Logs.add("Axes from ${e.deviceId}: " + axes.joinToString(" ") { "${MotionEvent.axisToString(it).removePrefix("AXIS_")}=${"%.2f".format(e.getAxisValue(it))}" } +
            " -> game gets left ${"%.2f,%.2f".format(sent[0], sent[1])} right ${"%.2f,%.2f".format(sent[2], sent[3])} buttons ${down.joinToString().ifEmpty { "none" }}")
    }

    /** A few lines per game, to see in logcat where a stick gets lost. */
    private fun log(e: MotionEvent, axes: List<Int>) {
        val now = SystemClock.uptimeMillis()
        if (logged >= 6 || now < nextLog || axes.none { it in STICK_AXES && abs(e.getAxisValue(it)) > 0.5f }) return
        logged++
        nextLog = now + 5000
        Log.i("DualWield", "Stick input from \"${e.device?.name}\" (id ${e.deviceId}, source 0x${e.source.toString(16)}): " +
            axes.joinToString(" ") { "${MotionEvent.axisToString(it).removePrefix("AXIS_")}=${"%.2f".format(e.getAxisValue(it))}" } +
            " -> left ${"%.2f %.2f".format(sent[0], sent[1])}, right ${"%.2f %.2f".format(sent[2], sent[3])}, as D-pad: $stickAsDpad")
    }

    private fun level(t: Controls.Target): Float {
        val own = controls.inputs(t).maxOfOrNull { i -> devices.values.maxOfOrNull { it[i] ?: 0f } ?: 0f } ?: 0f
        val stick = if (stickAsDpad) STICK_FOR_DPAD[t] else null
        return if (stick == null) own else maxOf(own, level(stick))
    }

    private val sent = FloatArray(4)

    private fun update() {
        val stick = FloatArray(4)
        for (t in Controls.Target.entries) {
            val v = level(t)
            if (t.axis >= 0) { stick[t.axis] += t.sign * v; continue }
            val on = v > if (t in down) 0.35f else 0.45f
            if (on == t in down) continue
            if (on) down += t else down -= t
            if (t.pad >= 0) engine.setButton(t.pad, on) else if (on) shortcut(t)
        }
        for (i in stick.indices) { sent[i] = stick[i].coerceIn(-1f, 1f); engine.setAxis(i, sent[i]) }
    }

    fun release() {
        devices.clear()
        down.clear()
        for (i in 0 until 16) engine.setButton(i, false)
        for (i in 0 until 4) engine.setAxis(i, 0f)
    }
}

/** The remapping screen, shared by the library and the in-game menu. */
fun Activity.controlsMenu(selected: Int = 0, game: Pair<Sys, String>? = null, onClosed: () -> Unit = {}) {
    val controls = Controls.load(this)
    val targets = Controls.Target.entries
    val ui = Handler(Looper.getMainLooper())
    var picked = false
    fun again(i: Int) { ui.post { controlsMenu(i, game, onClosed) } }
    val dpad = Controls.stickDpad(this)
    val here = game?.let { Controls.stickAsDpad(this, it.first, it.second) }
    val extra = targets.size
    val items = targets.mapIndexed { i, t ->
        MenuItem(t.label, controls.describe(t), "gamepad") {
            picked = true
            captureInput(t.label) { input ->
                if (input != null) { controls.assign(t, input); controls.save(this) }
                again(i)
            }
        }
    } + MenuItem("Swap A/B and X/Y", null, "swap") { picked = true; controls.swapFaceButtons(); controls.save(this); again(extra) } +
        MenuItem(if (game == null) "Left stick also works as D-pad" else "Left stick also works as D-pad in this game",
            if (here == null) dpad.label else if (here) "On" else "Off", "pad") {
            picked = true
            if (game != null) Controls.setStickAsDpad(this, game.first, game.second, here != true)
            else Controls.setStickDpad(this, Controls.Companion.StickDpad.entries.let { it[(dpad.ordinal + 1) % it.size] })
            again(extra + 1)
        } +
        MenuItem("Test buttons and sticks", null, "check") { picked = true; testInput { again(extra + 2) } } +
        MenuItem("Reset to defaults", null, "restart") { picked = true; Controls.reset(this); again(extra + 3) }
    glassMenu("Controls", items, "Used for every system. Choose an action, then press the button you want.", selected) {
        ui.post { ui.post { if (!picked) onClosed() } }
    }
}

/** A small centred panel that sees raw controller events. */
private abstract class InputDialog(a: Activity, title: String, text: String, hint: String) :
    Dialog(a, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {
    protected val body: TextView

    init {
        lateinit var second: TextView
        setContentView(LinearLayout(a).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { dismiss() }
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = a.glassPanel()
                setPadding(a.dp(40), a.dp(28), a.dp(40), a.dp(28))
                fun line(s: String, size: Float, color: Int) = a.label(s, size, if (size > 20) 700 else 400, color, 14).apply {
                    gravity = Gravity.CENTER; setPadding(0, a.dp(5), 0, a.dp(5))
                }.also(::addView)
                line(title, 24f, INK)
                second = line(text, 17f, INK)
                line(hint, 14f, INK_MUTED)
            }, LinearLayout.LayoutParams(a.dp(480), -2))
        })
        body = second
        window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    abstract fun key(e: KeyEvent)
    abstract fun motion(e: MotionEvent)

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_VOLUME_UP || e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return super.dispatchKeyEvent(e)
        if (e.keyCode == KeyEvent.KEYCODE_BACK) { if (e.action == KeyEvent.ACTION_UP) dismiss() } else key(e)
        return true
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_JOYSTICK)) return super.dispatchGenericMotionEvent(e)
        motion(e)
        return true
    }
}

/** Waits for one button press or stick push. Reports null on Back, a tap or after 8 seconds. */
private fun Activity.captureInput(label: String, done: (String?) -> Unit) {
    val ui = Handler(Looper.getMainLooper())
    var result: String? = null
    val dialog = object : InputDialog(this, label, "Press a button or push a stick", "Back or a tap cancels") {
        private val rest = HashMap<Int, Float>()

        /** Closes on the release, so it does not leak into the menu that opens next. */
        override fun key(e: KeyEvent) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0 && result == null) result = "k${e.keyCode}"
            else if (e.action == KeyEvent.ACTION_UP && result == "k${e.keyCode}") dismiss()
        }

        override fun motion(e: MotionEvent) {
            // Strongest first, so a slightly diagonal push still picks the intended direction.
            for (a in Controls.axes(e.device).sortedByDescending { abs(Controls.value(e, it) - (rest[it] ?: 0f)) }) {
                val v = Controls.value(e, a)
                // Some triggers rest at -1; only movement away from the resting value counts.
                val base = rest.getOrPut(a) { if (v < -0.9f && a !in STICKS) v else 0f }
                if (result == null && abs(v - base) > 0.7f) result = "a$a" + if (v > base) "+" else "-"
                else if (result?.dropLast(1) == "a$a" && abs(v - base) < 0.3f) dismiss()
            }
        }
    }
    val timeout = Runnable { result = null; dialog.dismiss() }
    dialog.setOnDismissListener { ui.removeCallbacks(timeout); done(result) }
    ui.postDelayed(timeout, 8000)
    dialog.show()
}

/** Shows what the controller really sends, to tell a controller problem from a game that ignores the sticks. */
internal fun Activity.testInput(done: () -> Unit) {
    val dialog = object : InputDialog(this, "Test buttons and sticks", "Move a stick or press a button", "Back or a tap closes this") {
        private var button = "none yet"
        private var axes = "Sticks: nothing received yet"
        private var device = ""
        private fun render() { body.text = "$axes\n\nLast button: $button\n$device" }
        override fun key(e: KeyEvent) {
            if (e.action == KeyEvent.ACTION_DOWN) button = Controls.inputName("k${e.keyCode}")
            device = e.device?.name.orEmpty()
            render()
        }
        override fun motion(e: MotionEvent) {
            axes = Controls.axes(e.device).sorted().joinToString("\n") { a ->
                val name = AXIS_NAMES[a] ?: MotionEvent.axisToString(a).removePrefix("AXIS_")
                "$name   ${"%+.2f".format(e.getAxisValue(a))}"
            }
            device = e.device?.name.orEmpty()
            render()
        }
    }
    dialog.setOnDismissListener { done() }
    dialog.show()
}

private val AXIS_NAMES = mapOf(
    MotionEvent.AXIS_X to "Left stick, left/right", MotionEvent.AXIS_Y to "Left stick, up/down",
    MotionEvent.AXIS_Z to "Right stick, left/right", MotionEvent.AXIS_RZ to "Right stick, up/down",
    MotionEvent.AXIS_HAT_X to "D-pad, left/right", MotionEvent.AXIS_HAT_Y to "D-pad, up/down",
)
private val STICK_FOR_DPAD = mapOf(
    Controls.Target.UP to Controls.Target.LS_UP, Controls.Target.DOWN to Controls.Target.LS_DOWN,
    Controls.Target.LEFT to Controls.Target.LS_LEFT, Controls.Target.RIGHT to Controls.Target.LS_RIGHT,
)
/** The axes sticks use; RX/RY only on pads without Z/RZ. */
private val STICK_AXES = setOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
private val STICK_INPUTS = STICK_AXES.flatMap { listOf("a$it+", "a$it-") }.toSet()
private val STICKS = setOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y)

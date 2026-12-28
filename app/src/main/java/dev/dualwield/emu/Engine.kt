package dev.dualwield.emu

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.view.Surface
import android.widget.EditText
import dev.dualwield.emu.net.RoomLink
import org.yuzu.yuzu_emu.EngineLibrary
import org.yuzu.yuzu_emu.NativeLibrary
import org.yuzu.yuzu_emu.features.input.NativeInput
import org.yuzu.yuzu_emu.features.input.Rumble
import org.yuzu.yuzu_emu.utils.GameMetadata
import org.yuzu.yuzu_emu.utils.NativeConfig
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** What the game screen needs from an emulator: either a libretro core or the Switch engine. */
interface Engine {
    /** Save states, fast forward of cores and picture options exist only where this is true. */
    val libretro: Boolean
    fun setSurface(index: Int, surface: Surface?)
    fun setPaused(paused: Boolean)
    fun setButton(id: Int, down: Boolean)
    fun setAxis(axis: Int, value: Float)
    fun touch(window: Int, x: Float, y: Float, action: Int): Boolean
    fun setDisplay(filter: Int, integerScale: Boolean, swap: Boolean, fill: Boolean, exact: Boolean)
    fun setFastForward(on: Boolean)
    fun fps(): Float
    fun reset()
    fun setOption(key: String, value: String)
    fun options(): String
    fun stop(timeoutMs: Int): Boolean
}

object CoreEngine : Engine {
    override val libretro = true
    override fun setSurface(index: Int, surface: Surface?) = Native.setSurface(index, surface)
    override fun setPaused(paused: Boolean) = Native.setPaused(paused)
    override fun setButton(id: Int, down: Boolean) = Native.setButton(id, down)
    override fun setAxis(axis: Int, value: Float) = Native.setAxis(axis, value)
    override fun touch(window: Int, x: Float, y: Float, action: Int) = Native.touch(window, x, y, action)
    override fun setDisplay(filter: Int, integerScale: Boolean, swap: Boolean, fill: Boolean, exact: Boolean) =
        Native.setDisplay(filter, integerScale, swap, fill, exact)
    override fun setFastForward(on: Boolean) = Native.setFastForward(on)
    override fun fps() = Native.fps()
    override fun reset() = Native.reset()
    override fun setOption(key: String, value: String) = Native.setOption(key, value)
    override fun options(): String = Native.options()
    override fun stop(timeoutMs: Int) = Native.stop(timeoutMs)
}

/** Runs Switch games with Eden's engine. It draws to one window, so swapping screens hands it the other one. */
class SwitchEngine(private val activity: Activity, private val screen: () -> Float, private val event: (Int, String) -> Unit) : Engine, NativeLibrary.Host {
    override val libretro = false
    private val second = Switch.second
    private val lock = ReentrantLock(); private val changed = lock.newCondition()
    private val surfaces = arrayOfNulls<Surface>(2)
    private var shown: Surface? = null
    private var swap = false
    private var fill = false
    private var wantPause = false
    private var paused = false
    private var ready = false
    @Volatile private var stopping = false
    @Volatile private var frames = 0
    @Volatile private var next = -1
    private val ended = CountDownLatch(1)
    private val axes = FloatArray(4)
    /** Set before [play] when friends take part. */
    var link: RoomLink? = null

    /** Blocks until the game ends. */
    fun play(game: File, title: String, driverDir: String, driverName: String) {
        val libs = activity.applicationInfo.nativeLibraryDir + "/"
        if (second) EngineLibrary.name = EngineLibrary.SECOND
        NativeLibrary.host = this
        NativeLibrary.setAppDirectory(Switch.dir.path)
        NativeConfig.initializeGlobalConfig()
        File(Switch.dir, "play_time").mkdirs()
        for (o in SwitchSettings.all) apply(o, SwitchSettings.value(activity, o))
        NativeConfig.setBoolean("airplane_mode", true)
        NativeLibrary.initializeSystem(false)
        var last = 0
        NativeInput.registerController(Rumble { v ->
            val amp = (v * 255).toInt().coerceIn(0, 255)
            if (amp != last) { last = amp; event(GameActivity.EV_RUMBLE, amp.toString()) }
        })
        NativeLibrary.reloadProfiles()
        // False also when only the newest firmware's keys are missing, and older games run without those.
        if (!NativeLibrary.reloadKeys()) Logs.add("The Switch keys do not cover the newest firmware")
        Logs.add("Switch engine ready, firmware ${if (NativeLibrary.isFirmwareAvailable()) NativeLibrary.firmwareVersion() else "not installed"}")
        if (SwitchSettings.on(activity, SwitchSettings.UPDATES)) for (f in Switch.addOns(game, title)) { Logs.add("Update or DLC: ${f.name}"); NativeLibrary.addGameFolderFileToFilesystemProvider(f.path) }
        if (!GameMetadata.getIsValid(game.path)) {
            failed = true
            event(GameActivity.EV_FATAL, if (NativeLibrary.areKeysPresent()) "This file holds no game. It may be an update or DLC: keep it next to the game and start the game itself. If it is a game, its keys may be newer than your prod.keys."
                else "Switch games need the prod.keys of your own console. Add it in DualWield > Settings.")
            ended.countDown()
            return
        }
        id = GameMetadata.getProgramId(game.path).toULongOrNull()?.takeIf { it != 0UL }?.let { "%016X".format(it.toLong()) } ?: ""
        version = GameMetadata.getVersion(game.path, false)
        Logs.add("Title $id, version $version")
        if (id.isNotEmpty()) SwitchMods.remember(id, title)
        link?.let { if (!it.open(if (second) "eglantine" else "eden", title, id, NetGame.WAIT)) event(GameActivity.EV_MESSAGE, "${it.problem} The game starts without them.") }
        NativeLibrary.initializeGpuDriver(libs, driverDir, driverName, "")
        lock.withLock {
            while (!stopping && surface() == null) changed.await()
            ready = true
            show()
        }
        var program = 0
        while (!stopping) {
            next = -1
            for (o in SwitchSettings.all) apply(o, SwitchSettings.value(activity, o))
            prepareWide()
            prepareShaders()
            NativeLibrary.run(game.path, program, true)
            lock.withLock { running = false; paused = false }
            // Some games consist of several programs, and "Restart game" also ends up here.
            if (next < 0) break
            program = next
        }
        ended.countDown()
        link?.close()
        if (!stopping && !failed) event(GameActivity.EV_CORE_EXIT, "")
    }

    // ------------------------------------------------------------ window and pause

    /** The engine looks for this file, and stops its work when the file goes away. */
    private val prepare get() = File(Switch.dir, "shader/${id.lowercase()}/prepare")

    /** The wish holds for one start, so that a crash can not come back at every start. */
    private fun prepareShaders() {
        if (id.isEmpty() || second) return
        prepare.delete()
        if (!SwitchSettings.on(activity, SwitchSettings.PREPARE)) return
        SwitchSettings.set(activity, SwitchSettings.PREPARE, "false")
        prepare.parentFile!!.mkdirs()
        if (prepare.createNewFile()) (activity as? GameActivity)?.preparing({ prepare.exists() }) { prepare.delete() }
    }

    @Volatile private var running = false
    @Volatile private var failed = false

    private fun surface() = (if (swap) surfaces[1] else null) ?: surfaces[0]

    /** Call with the lock held. The engine must be paused before its window goes away. */
    private fun show() {
        if (!ready) return
        val s = surface()
        if (s !== shown) {
            if (s == null) { pause(true); NativeLibrary.surfaceDestroyed() } else NativeLibrary.surfaceChanged(s)
            shown = s
        }
        pause(wantPause || s == null)
    }

    private fun pause(on: Boolean) {
        if (!running || on == paused) return
        paused = on
        if (on) NativeLibrary.pauseEmulation() else NativeLibrary.unpauseEmulation()
    }

    override fun setSurface(index: Int, surface: Surface?) = lock.withLock {
        // The same Surface object can come back with another size.
        if (surface != null && surfaces[index] === surface && shown === surface) NativeLibrary.surfaceChanged(surface)
        surfaces[index] = surface
        show()
        changed.signalAll()
    }

    override fun setPaused(paused: Boolean) = lock.withLock { wantPause = paused; show() }

    override fun setDisplay(filter: Int, integerScale: Boolean, swap: Boolean, fill: Boolean, exact: Boolean) =
        lock.withLock {
            this.swap = swap
            if (this.fill != fill) { this.fill = fill; if (ready) reshape() }
            show()
        }

    // ------------------------------------------------------------ widescreen

    private var id = ""
    private var version = ""
    /** True while the running game draws the shape of this screen by itself. */
    @Volatile var wideView = false; private set
    val canWiden get() = SwitchMods.hasWide(id, version) && screen() > WIDE

    private fun aspect() = SwitchSettings.value(activity, SwitchSettings.ASPECT).toInt()

    /** The picture normally follows the Widescreen setting; a game without a wide view is stretched. */
    private fun shape() { NativeConfig.setInt(SwitchSettings.ASPECT, aspect().let { if (it >= 0) it else if (fill) 4 else 0 }) }

    /** Call with the lock held. The engine works out the shape when it is given a window. */
    private fun reshape() { shape(); shown?.let(NativeLibrary::surfaceChanged) }

    private fun prepareWide() {
        shape()
        if (id.isEmpty() || second) return
        val wanted = (aspect() == 4 || aspect() < 0 && fill) && screen() > WIDE
        wideView = wanted && SwitchMods.hasWide(id, version)
        SwitchMods.setWide(id, screen().takeIf { wideView })
        Logs.add("Screen shape %.3f, wide view %s".format(screen(), if (wideView) "on" else "off"))
        if (wanted && !wideView && SwitchMods.hasWide(id))
            event(GameActivity.EV_MESSAGE, "There is no wide view for version $version yet. Turn off Use game updates in Switch settings > Console to get it.")
    }

    // ------------------------------------------------------------ input

    override fun setButton(id: Int, down: Boolean) { if (ready) NativeInput.button(0, BUTTONS[id], down) }

    override fun setAxis(axis: Int, value: Float) {
        axes[axis] = value
        if (ready && axis % 2 == 1) NativeInput.stick(0, axis / 2, axes[axis - 1], -value)
        else if (ready) NativeInput.stick(0, axis / 2, value, -axes[axis + 1])
    }

    override fun touch(window: Int, x: Float, y: Float, action: Int): Boolean {
        if (!ready || (action != 2 && surfaces[window] !== shown)) return false
        when (action) { 0 -> NativeInput.onTouchPressed(0, x, y); 1 -> NativeInput.onTouchMoved(0, x, y); else -> NativeInput.onTouchReleased(0) }
        return true
    }

    // ------------------------------------------------------------ settings and speed

    private fun apply(o: SwitchOption, value: String) {
        if (o.key.startsWith("dw_") || o.key == SwitchSettings.ASPECT) return
        if (value == "true" || value == "false") NativeConfig.setBoolean(o.key, value == "true") else NativeConfig.setInt(o.key, value.toInt())
    }

    /** Settings that need a restart are read again before the game starts. */
    override fun setOption(key: String, value: String) {
        val o = SwitchSettings.all.firstOrNull { it.key == key } ?: return
        lock.withLock { if (ready && !o.restart) { if (key == SwitchSettings.ASPECT) reshape() else apply(o, value) } }
    }

    /** The Switch has its own menu, [SwitchSettings.Menu]. */
    override fun options() = "[]"

    override fun setFastForward(on: Boolean) { if (ready) NativeConfig.setBoolean("use_speed_limit", !on) }

    private var speed = 0f
    private var measured = 0L

    /** Reading the speed also resets the engine's counter, so callers share one reading per second. */
    @Synchronized override fun fps(): Float {
        val now = System.nanoTime()
        if (now - measured > 900_000_000) {
            measured = now
            speed = lock.withLock { if (running && frames > 0 && !paused) NativeLibrary.getPerfStats()[1].toFloat() else 0f }
        }
        return speed
    }

    // ------------------------------------------------------------ start and end

    override fun reset() { if (running) { next = 0; thread { NativeLibrary.stopEmulation() } } }

    override fun stop(timeoutMs: Int): Boolean {
        stopping = true
        if (Build.VERSION.SDK_INT >= 31) boost?.stop()
        lock.withLock { changed.signalAll(); if (!ready) return true }
        // A request that arrives while a game is still loading is forgotten, so ask until it has ended.
        thread { while (ended.count > 0) { NativeLibrary.stopEmulation(); Thread.sleep(200) } }
        return ended.await(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Comes once when the game is loaded and once more with its first picture. */
    override fun started() {
        frames++
        // Pausing before the first picture would be undone by the engine's own start.
        if (frames == 2) thread {
            lock.withLock { running = true; show() }
            event(GameActivity.EV_RUNNING, "First picture")
            if (Build.VERSION.SDK_INT >= 31 && boost == null && SwitchSettings.on(activity, SwitchSettings.BOOST)) boost = Boost(activity, ::fps).also { it.start() }
        }
    }

    override fun stopped(status: Int) { frames = 0 }

    override fun nextProgram(index: Int) { next = index }

    override fun failed(status: Int) {
        failed = true
        event(GameActivity.EV_FATAL, when (status) {
            3, 4 -> "This game needs the Switch firmware of your own console. Add it in DualWield > Settings."
            5 -> "The graphics driver could not be started. Try another one in DualWield > Settings > Graphics driver."
            else -> "The game could not be read (code $status). Its keys may be newer than your prod.keys, or the file may be damaged."
        })
    }

    private var boost: Boost? = null
    @Volatile private var drawn = 0L
    /** Comes from several threads, once for each shader. */
    override fun shaders(done: Int, total: Int) {
        val now = SystemClock.elapsedRealtime()
        if (done == 0 || done >= total) Logs.add("Saved shaders: $done of $total")
        else if (now - drawn < 100) return
        drawn = now
        (activity as? GameActivity)?.loading(done, total)
    }

    override fun askText(title: String, initial: String, max: Int, password: Boolean, canCancel: Boolean): String? {
        val answer = CompletableFuture<String?>()
        activity.runOnUiThread {
            if (activity.isFinishing) { answer.complete(null); return@runOnUiThread }
            val box = EditText(activity).apply {
                setText(initial); setSelection(text.length); setSingleLine()
                if (max > 0) filters = arrayOf(InputFilter.LengthFilter(max))
                if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title).setView(box).setCancelable(canCancel)
                .setPositiveButton("OK") { _, _ -> answer.complete(box.text.toString()) }
                .apply { if (canCancel) setNegativeButton("Cancel") { _, _ -> answer.complete(null) } }
                .setOnDismissListener { answer.complete(null) }.show()
            box.requestFocus()
        }
        return answer.get()
    }

    companion object {
        /** RetroPad order: B Y Select Start Up Down Left Right A X L R L2 R2 L3 R3. */
        private val BUTTONS = intArrayOf(1, 3, 11, 10, 13, 15, 12, 14, 0, 2, 6, 7, 8, 9, 4, 5)
        /** Screens up to about 16:9 need no wider view. */
        const val WIDE = 1.79f
    }
}

/** The user's own console files, and the updates and DLC that belong to a game. */
object Switch {
    /** True while a game runs in the newer engine, or while its settings are open in the library. Its files are kept apart, because it writes them in its own way. */
    @Volatile var second = false
    val dir get() = dir(second)
    fun dir(second: Boolean) = File(Store.system, if (second) "switch2" else "switch")
    private val TITLE = Regex("\\[(0[14][0-9A-Fa-f]{14})\\]")

    private fun keys(second: Boolean) = File(dir(second), "keys")
    private fun firmware(second: Boolean) = File(dir(second), "nand/system/Contents/registered")

    fun available(a: android.content.Context, second: Boolean = false) =
        File(a.applicationInfo.nativeLibraryDir, if (second) "lib${EngineLibrary.SECOND}.so" else "libyuzu-android.so").exists()
    fun hasKeys(second: Boolean = this.second) = File(keys(second), "prod.keys").length() > 0
    fun firmwareFiles(second: Boolean = this.second) = firmware(second).listFiles()?.size ?: 0

    /** Titles of the newer console begin with 04. */
    fun isSecond(f: File) = titleId(f.name)?.startsWith("04") == true

    private fun titleId(name: String) = TITLE.find(name)?.groupValues?.get(1)?.lowercase()

    /** Updates and DLC carry their own id in the usual file names; the ids of games end in 000. */
    fun isAddOn(f: File): Boolean = titleId(f.name)?.let { !it.endsWith("000") }
        ?: (f.name.contains(Regex("[\\[(](UPD|UPDATE|DLC)[\\])]", RegexOption.IGNORE_CASE)) || isVersion(f))

    private val VERSION = Regex("(?<![A-Za-z0-9])v(\\d+(\\.\\d+)+)(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)

    /** "Game v1.2.0.nsp" is an update if the game itself lies next to it. */
    private fun isVersion(f: File): Boolean {
        if (f.extension.lowercase() != "nsp" || (VERSION.find(f.name)?.groupValues?.get(1) ?: return false) == "1.0.0") return false
        val name = plain(f)
        return f.parentFile?.listFiles().orEmpty().any { it != f && it.isFile && it.extension.lowercase() in setOf("nsp", "xci") && VERSION.find(it.name)?.groupValues?.get(1).let { v -> v == null || v == "1.0.0" } &&
            titleId(it.name).let { t -> t == null || t.endsWith("000") } && plain(it) == name }
    }

    /** The title without version and punctuation. */
    private fun plain(f: File) = Store.cleanTitle(VERSION.replace(f.nameWithoutExtension, "")).lowercase().filter(Char::isLetterOrDigit)

    /** Files next to the game, or one folder below, that are named as its update or DLC. */
    fun addOns(game: File, title: String): List<File> {
        val id = titleId(game.name)
        // A DLC id has the game's id plus 0x1000, an update id plus 0x800.
        fun base(x: String) = x.toLong(16) and 0x1fffL.inv()
        return game.parentFile?.walkTopDown()?.maxDepth(2).orEmpty().filter { f ->
            f != game && f.isFile && f.extension.lowercase() in setOf("nsp", "xci") && isAddOn(f) &&
                (titleId(f.name)?.let { id != null && base(it) == base(id) } ?: (Store.cleanTitle(f.nameWithoutExtension) == title || plain(f) == plain(game)))
        }.toList()
    }

    /** Accepts prod.keys or title.keys themselves, or a zip with keys, firmware (.nca files) or both. Returns what was added. */
    fun install(file: File, second: Boolean = this.second): String {
        val keys = keys(second); val firmware = firmware(second)
        val head = file.inputStream().use { i -> ByteArray(2).also { i.read(it) } }
        if (head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) {
            check(isKeys(file)) { "That is neither a key file nor a zip with keys or firmware." }
            val name = if (file.name.contains("title", true)) "title.keys" else "prod.keys"
            keys.mkdirs(); file.copyTo(File(keys, name), true)
            return "$name was added."
        }
        val tmp = File(dir(second), "import").apply { deleteRecursively(); mkdirs() }
        try {
            var nca = 0
            var key = 0
            file.inputStream().use { i -> Store.unzip(i) { path ->
                val parts = path.replace('\\', '/').split('/')
                // Some dumps store a file as a folder: "name.nca/00".
                val name = if (parts.last() == "00" && parts.size > 1) parts[parts.size - 2] else parts.last()
                when {
                    name.endsWith(".nca", true) -> { nca++; File(tmp, name) }
                    name.equals("prod.keys", true) || name.equals("title.keys", true) -> { key++; keys.mkdirs(); File(keys, name.lowercase()) }
                    else -> null
                }
            } }
            check(nca + key > 0) { "That zip holds no keys and no firmware." }
            if (nca > 0) {
                firmware.deleteRecursively()
                firmware.parentFile!!.mkdirs()
                check(tmp.renameTo(firmware)) { "The firmware could not be stored." }
            }
            return listOfNotNull("Keys".takeIf { key > 0 }, "Firmware ($nca files)".takeIf { nca > 0 }).joinToString(" and ") + " added."
        } finally { tmp.deleteRecursively() }
    }

    private fun isKeys(f: File) = f.length() in 1..4_000_000 &&
        f.bufferedReader().useLines { l -> l.take(200).any { it.matches(Regex("\\s*[0-9a-z_]+\\s*=\\s*[0-9a-fA-F]{16,}\\s*")) } }
}

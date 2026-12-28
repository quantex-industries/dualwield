package dev.dualwield.emu

import android.app.Activity
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * A test log the user can share. It stays on the device until they do. The game process writes one file per
 * game with the setup, everything the controller sends and what became of it; sharing adds DualWield's part of the system log.
 */
object Logs {
    private const val TAG = "DualWield"
    private const val MAX_LINES = 6000
    private val writer = Executors.newSingleThreadExecutor()
    private val dir get() = File(Store.root, "logs")
    @Volatile private var file: File? = null
    private var lines = 0

    fun on(c: Context) = Store.prefs(c).getBoolean("test_log", true)
    fun set(c: Context, on: Boolean) { Store.prefs(c).edit().putBoolean("test_log", on).commit() }
    /** True while a game is being logged. */
    val active get() = file != null

    private fun time(pattern: String) = SimpleDateFormat(pattern, Locale.US).format(Date())

    /** Starts the log of one game and keeps the last five. */
    fun start(c: Context, title: String) {
        if (!on(c)) return
        val text = "$title\n${setup(c)}\n"
        writer.execute { runCatching {
            dir.mkdirs()
            dir.listFiles { f -> f.name.startsWith("game-") }?.sortedByDescending { it.name }?.drop(4)?.forEach { it.delete() }
            file = File(dir, "game-${time("yyyyMMdd-HHmmss")}.txt").apply { writeText(text) }
        } }
    }

    fun add(line: String) {
        Log.i(TAG, line)
        val f = file ?: return
        val stamp = time("HH:mm:ss.SSS")
        writer.execute { if (lines++ < MAX_LINES) runCatching { f.appendText("$stamp $line\n") } }
    }

    /** Device, screens, controllers and settings. No account, serial number or other identifier. */
    fun setup(c: Context) = buildString {
        val v = runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull()
        appendLine("DualWield $v, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${time("yyyy-MM-dd HH:mm")}")
        appendLine("GPU: ${runCatching { Native.gpuName() }.getOrNull()}")
        for (d in c.getSystemService(DisplayManager::class.java).displays)
            appendLine("Screen ${d.displayId}: ${d.mode.physicalWidth}x${d.mode.physicalHeight} at ${d.mode.refreshRate} Hz, ${d.name}")
        for (id in InputDevice.getDeviceIds()) {
            val d = InputDevice.getDevice(id) ?: continue
            if (!d.supportsSource(InputDevice.SOURCE_JOYSTICK) && !d.supportsSource(InputDevice.SOURCE_GAMEPAD)) continue
            appendLine("Controller $id: ${d.name}, vendor ${d.vendorId}, product ${d.productId}, sources 0x${d.sources.toString(16)}")
            for (r in d.motionRanges) appendLine("  ${MotionEvent.axisToString(r.axis)} source 0x${r.source.toString(16)}: ${r.min}..${r.max}, flat ${r.flat}, fuzz ${r.fuzz}")
        }
        // Folders and the list of played games are left out.
        for ((k, value) in Store.prefs(c).all.toSortedMap()) if (k != "folders" && k != "recent") appendLine("Setting $k = $value")
    }

    fun systemLog(): String = runCatching {
        // Android only lets an app read its own lines, from all of its processes.
        val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "4000").redirectErrorStream(true).start()
        // The PS2 core lists desktop keyboard shortcuts that do not exist here.
        p.inputStream.bufferedReader().useLines { all -> all.filter { "Invalid binding: 'Keyboard" !in it }.joinToString("\n") }
    }.getOrElse { "The system log could not be read: ${it.message}" }

    /** Builds one text file off the main thread and opens Android's share sheet. */
    fun share(a: Activity) = thread {
        val result = runCatching {
            val out = File(a.cacheDir, "share").apply { mkdirs() }.let { File(it, LogProvider.NAME) }
            out.bufferedWriter().use { w ->
                w.write("===== Now =====\n${setup(a)}")
                val games = dir.listFiles { f -> f.name.startsWith("game-") }?.sortedByDescending { it.name }.orEmpty()
                for (g in games.take(3)) w.write("\n===== ${g.name} =====\n${g.readText()}")
                w.write("\n===== System log =====\n${systemLog()}")
            }
        }
        a.runOnUiThread {
            if (a.isFinishing) return@runOnUiThread
            result.exceptionOrNull()?.let { a.glassMessage("The log could not be made", it.message ?: "Unknown error", "Close") {}; return@runOnUiThread }
            val uri = Uri.parse("content://${a.packageName}.logs/${LogProvider.NAME}")
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, "DualWield log").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri("DualWield log", uri)
            a.startActivity(Intent.createChooser(send, "Share DualWield log").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    /** The logs of the last games, newest first. */
    fun games(): List<File> = dir.listFiles { f -> f.name.startsWith("game-") }?.sortedByDescending { it.name }.orEmpty()

    fun clear() { dir.listFiles { f -> f.name.startsWith("game-") }?.forEach { it.delete() } }
}

/** Settings > Test log. */
fun Activity.logMenu(selected: Int = 0, back: () -> Unit) {
    val on = Logs.on(this)
    var stay = false
    fun again(i: Int) { stay = true; window.decorView.post { logMenu(i, back) } }
    glassMenu("Test log", listOf(
        MenuItem("Share log", null, "link") { stay = true; Logs.share(this) },
        MenuItem("Record games", if (on) "On" else "Off", "check") { Logs.set(this, !on); again(1) },
        MenuItem("Delete logs", null, "restart") { Logs.clear(); again(2) },
    ), "Records buttons, sticks, screens, graphics driver and errors while you play. It includes the names of the games. " +
        "Nothing is sent unless you share it or send a report.", selected) { window.decorView.post { window.decorView.post { if (!stay) back() } } }
}

/** Hands the finished log, and nothing else, to the app the user picked in the share sheet. */
class LogProvider : ContentProvider() {
    companion object { const val NAME = "dualwield-log.txt" }

    private fun file(uri: Uri) = File(context!!.cacheDir, "share/$NAME").takeIf { uri.lastPathSegment == NAME && it.isFile }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "text/plain"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
        file(uri)?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor {
        val columns = p ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            file(uri)?.let { f -> addRow(columns.map { when (it) { OpenableColumns.DISPLAY_NAME -> NAME; OpenableColumns.SIZE -> f.length(); else -> null } }) }
        }
    }
    override fun insert(uri: Uri, v: ContentValues?): Uri? = null
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
}

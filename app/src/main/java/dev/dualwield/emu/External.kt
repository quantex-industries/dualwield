package dev.dualwield.emu

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Consoles that DualWield has no engine for. Their games are started in another emulator, if it is installed. */
object External {
    class App(val name: String, val page: String, val packages: List<String>, val start: (Context, String, File) -> Intent)

    /** Thrown when no app for the console is installed, so that the library can offer its page. */
    class Missing(val app: App, console: String) :
        Exception("$console games run in ${app.name}, a separate app. Install it from its own page, set it up once, and start the game here again.")

    val apps = mapOf(
        // Only while DualWield comes without the newer Switch engine.
        Sys.SWITCH2 to App("Eglantine", "https://github.com/Eglantine-Community/Eglantine/releases", listOf("dev.eglantine.eglantine_emulator")) { c, pkg, f ->
            Intent(Intent.ACTION_VIEW).setClassName(pkg, "org.yuzu.yuzu_emu.activities.EmulationActivity").setDataAndType(GameProvider.uri(c, f), "application/octet-stream")
        },
        Sys.X360 to App("Xendroid+", "https://github.com/phforner0/Xendroid-Plus/releases", listOf("xendroid.compose.fork", "xendroid.compose")) { c, pkg, f ->
            val uri = GameProvider.uri(c, f)
            Intent(Intent.ACTION_VIEW).setClassName(pkg, "xendroid.compose.EmulatorHostActivity").setData(uri).putExtra("game_uri", uri.toString())
        },
        Sys.PS4 to App("Bachata S4", "https://github.com/JICA98/Bachata-S4/releases", listOf("com.bachatas4.android.github", "com.bachatas4.android")) { _, pkg, f ->
            // It takes the id of a game that was imported there before.
            val id = ps4(f)["TITLE_ID"] ?: error("The id of this game could not be read.")
            Intent(Intent.ACTION_VIEW).setClassName(pkg, "com.bachatas4.android.DirectLaunchActivity").putExtra("game_id", id)
        },
    )

    fun app(c: Context, s: Sys): App? = apps[s]?.takeIf { s != Sys.SWITCH2 || !Switch.available(c, true) }

    fun installed(c: Context, s: Sys): String? = apps[s]?.packages?.firstOrNull { p -> runCatching { c.packageManager.getPackageInfo(p, 0) }.isSuccess }

    fun intent(c: Context, s: Sys, f: File): Intent {
        val app = apps.getValue(s)
        val pkg = installed(c, s) ?: throw Missing(app, s.label)
        return app.start(c, pkg, f).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun ps4Info(eboot: File) = File(eboot.parentFile, "sce_sys/param.sfo")

    /** Text entries of a PS4 game's param.sfo, such as TITLE and TITLE_ID. */
    fun ps4(eboot: File): Map<String, String> = runCatching {
        val f = ps4Info(eboot)
        check(f.length() in 20..1_000_000)
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        check(b.getInt(0) == 0x46535000) // "\0PSF"
        val names = b.getInt(8); val data = b.getInt(12)
        fun text(at: Int, max: Int): String {
            var n = 0
            while (n < max && b.get(at + n) != 0.toByte()) n++
            return String(b.array(), at, n)
        }
        (0 until b.getInt(16).coerceIn(0, 256)).filter { b.getShort(20 + it * 16 + 2).toInt() == 0x0204 }
            .associate { i -> val e = 20 + i * 16
                text(names + b.getShort(e).toInt().and(0xFFFF), 64) to text(data + b.getInt(e + 12), b.getInt(e + 4)) }
    }.getOrDefault(emptyMap())
}

/** Looks into disc images of both Xbox consoles. */
object Disc {
    private const val MAGIC = "MICROSOFT*XBOX*MEDIA"
    /** Where the game part starts: images without the video part, then discs of the first console and three kinds of the second. */
    private val STARTS = longArrayOf(0, 0x18300000, 0xFD90000, 0x2080000)

    /** Tells the consoles apart by the program in the main folder, or null if this is no Xbox disc. */
    fun xbox(f: File): Sys? = runCatching {
        RandomAccessFile(f, "r").use { r ->
            for (start in STARTS) {
                if (start + 0x10800 > r.length()) continue
                val head = ByteArray(28)
                r.seek(start + 0x10000); r.readFully(head)
                if (String(head, 0, 20, Charsets.US_ASCII) != MAGIC) continue
                val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
                val root = ByteArray(b.getInt(24).coerceIn(0, 65536))
                r.seek(start + (b.getInt(20).toLong() and 0xFFFFFFFFL) * 2048); r.readFully(root)
                val names = String(root, Charsets.ISO_8859_1).lowercase()
                return@use if ("default.xex" in names) Sys.X360 else if ("default.xbe" in names) Sys.XBOX else if (start > 0x10000000 || start == 0L) Sys.XBOX else Sys.X360
            }
            null
        }
    }.getOrNull()
}

/** Hands one game file at a time to the app that DualWield starts with it. Other apps can not ask for files here. */
class GameProvider : ContentProvider() {
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(File(uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun getType(uri: Uri) = "application/octet-stream"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): MatrixCursor {
        val f = File(uri.path!!)
        val cols = (projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(cols.toTypedArray()).apply { addRow(cols.map { if (it == OpenableColumns.SIZE) f.length() else f.name }) }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

    companion object {
        fun uri(c: Context, f: File): Uri = Uri.Builder().scheme("content").authority("${c.packageName}.games").path(f.path).build()
    }
}

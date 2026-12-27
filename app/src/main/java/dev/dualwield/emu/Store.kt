@file:Suppress("DEPRECATION")
package dev.dualwield.emu

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.Os
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

object Store {
    val root get() = File(Environment.getExternalStorageDirectory(), "DualWield")
    val system get() = File(root, "system")
    val bios get() = File(system, "pcsx2/bios")
    fun saves(s: Sys) = File(root, "saves/${s.id}")
    fun states(s: Sys) = File(root, "states/${s.id}")

    /** The game process also writes settings, so always reload from disk. */
    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("settings", Context.MODE_MULTI_PROCESS)

    fun hasAccess(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == 0

    fun prepareFolders() {
        bios.mkdirs()
        for (s in Sys.entries) { saves(s).mkdirs(); states(s).mkdirs() }
        // Keep covers and textures out of the gallery.
        runCatching { File(root, ".nomedia").createNewFile() }
    }

    fun volumes(c: Context): List<File> {
        val found = LinkedHashSet<File>()
        found += Environment.getExternalStorageDirectory()
        if (Build.VERSION.SDK_INT >= 30)
            c.getSystemService(StorageManager::class.java).storageVolumes.mapNotNullTo(found) { it.directory }
        c.getExternalFilesDirs(null).filterNotNull().mapTo(found) { File(it.path.substringBefore("/Android/")) }
        return found.filter { it.canRead() }
    }

    fun extraFolders(c: Context): Set<String> = prefs(c).getStringSet("folders", emptySet())!!

    data class Game(val file: File, val system: Sys) { val title get() = file.nameWithoutExtension }

    fun scan(c: Context): List<Game> {
        val names = setOf("roms", "rom", "games", "emulation")
        val roots = volumes(c).flatMap { v ->
            v.listFiles { f -> f.isDirectory && (f.name.lowercase() in names || Sys.byId(f.name) != null) }?.toList().orEmpty()
        } + extraFolders(c).map(::File)
        return roots.asSequence()
            .flatMap { it.walkTopDown().maxDepth(5).onEnter { d -> !d.name.startsWith(".") } }
            .filter { it.isFile && !it.name.startsWith(".") }
            .mapNotNull { f -> Sys.detect(f)?.let { Game(f, it) } }
            .distinctBy { it.file.path }
            .sortedBy { it.title.lowercase() }
            .toList()
    }

    /** Turns what a frontend sends (path, file://, content://) into a file the cores can open. */
    fun resolve(c: Context, uri: Uri): File? {
        if (uri.scheme == null || uri.scheme == "file") return uri.path?.let(::File)?.takeIf { it.canRead() }
        if (uri.scheme != "content") return null
        // Most providers are backed by a real file: ask the kernel which one.
        runCatching {
            c.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val link = Os.readlink("/proc/self/fd/${pfd.fd}")
                    .replace(Regex("^/mnt/(user|pass_through|installer|androidwritable)/\\d+/"), "/storage/")
                    .replace(Regex("^/data/media/(\\d+)/"), "/storage/emulated/$1/")
                    .replace(Regex("^/mnt/media_rw/"), "/storage/")
                File(link).takeIf { it.isFile && it.canRead() && link.startsWith("/storage/") }
            }
        }.getOrNull()?.let { return it }
        // Storage Access Framework ids look like "1234-ABCD:ROMs/game.nds".
        runCatching {
            val id = android.provider.DocumentsContract.getDocumentId(uri)
            val (vol, rel) = id.split(":", limit = 2)
            val base = if (vol == "primary") Environment.getExternalStorageDirectory() else File("/storage/$vol")
            File(base, rel).takeIf { it.canRead() }
        }.getOrNull()?.let { return it }
        // Last resort: copy it.
        return runCatching {
            val name = File(displayName(c, uri) ?: uri.lastPathSegment ?: "game").name
            val dir = File(c.cacheDir, "import").apply { deleteRecursively(); mkdirs() }
            File(dir, name).also { out -> c.contentResolver.openInputStream(uri)!!.use { i -> out.outputStream().use { i.copyTo(it) } } }
        }.getOrNull()
    }

    fun displayName(c: Context, uri: Uri): String? = runCatching {
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    fun archiveNames(file: File): List<String> =
        if (file.extension.equals("7z", true)) SevenZFile.builder().setFile(file).get().use { z -> z.entries.map { it.name } }
        else ZipFile(file).use { z -> z.entries().asSequence().map { it.name }.toList() }

    /** Extracts the game from an archive; other files are used where they are. */
    fun unpack(c: Context, file: File, s: Sys): File {
        if (file.extension.lowercase() !in Sys.ARCHIVES) return file
        val dir = File(c.cacheDir, "unpacked").apply { deleteRecursively(); mkdirs() }
        val name = archiveNames(file).firstOrNull { it.substringAfterLast('.', "").lowercase() in s.extensions }
            ?: error("This archive has no ${s.label} game in it.")
        val out = File(dir, "game." + name.substringAfterLast('.').lowercase())
        if (file.extension.equals("7z", true)) SevenZFile.builder().setFile(file).get().use { z ->
            val e = z.entries.first { it.name == name }
            z.getInputStream(e).use { i -> out.outputStream().use { i.copyTo(it) } }
        } else ZipFile(file).use { z ->
            z.getInputStream(z.getEntry(name)).use { i -> out.outputStream().use { i.copyTo(it) } }
        }
        return out
    }

    fun installPs2Resources(c: Context) {
        val dir = File(system, "pcsx2/resources")
        val marker = File(dir, ".dualwield")
        val want = c.assets.open("pcsx2_resources.zip").use { it.available().toString() }
        if (marker.exists() && marker.readText() == want) return
        val base = dir.canonicalPath + "/"
        c.assets.open("pcsx2_resources.zip").use { unzip(it) { name ->
            File(dir, name).takeIf { f -> f.canonicalPath.startsWith(base) }?.also { f -> f.parentFile!!.mkdirs() }
        } }
        marker.writeText(want)
    }

    fun unzip(input: InputStream, target: (String) -> File?) {
        ZipInputStream(input).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) target(e.name)?.outputStream()?.use { z.copyTo(it) }
            }
        }
    }
}

/** Vulkan driver selection. Packages use the AdrenoTools zip format (meta.json + .so). */
object Driver {
    const val SYSTEM = "system"
    const val TURNIP = "turnip"
    const val CUSTOM = "custom"

    fun selected(c: Context) = Store.prefs(c).getString("driver", TURNIP)!!
    fun select(c: Context, id: String) { Store.prefs(c).edit().putString("driver", id).commit() }

    // dlopen refuses libraries on shared storage, so drivers live in private app storage.
    private fun dir(c: Context, id: String) = File(c.filesDir, "drivers/$id")

    fun name(c: Context, id: String): String? = when (id) {
        SYSTEM -> "System driver"
        else -> runCatching { JSONObject(File(dir(c, id), "meta.json").readText()).getString("name") }.getOrNull()
    }

    fun install(c: Context, id: String, input: InputStream) {
        val tmp = dir(c, "$id.tmp").apply { deleteRecursively(); mkdirs() }
        Store.unzip(input) { n -> File(tmp, File(n).name) }
        val lib = runCatching { JSONObject(File(tmp, "meta.json").readText()).getString("libraryName") }.getOrNull()
        if (lib == null || !File(tmp, File(lib).name).isFile) {
            tmp.deleteRecursively()
            error("That file is not an AdrenoTools driver package.")
        }
        tmp.listFiles()?.forEach { it.setReadOnly() }
        dir(c, id).deleteRecursively()
        check(tmp.renameTo(dir(c, id))) { "The driver could not be installed." }
    }

    /** Directory and library name to load, or two empty strings for the system driver. */
    fun resolve(c: Context): Pair<String, String> {
        val id = selected(c)
        if (id == SYSTEM || !Native.gpuName().contains(Regex("Adreno.*\\b[67]\\d\\d"))) return "" to ""
        if (id == TURNIP && name(c, TURNIP) == null) c.assets.open("turnip.zip").use { install(c, TURNIP, it) }
        val d = dir(c, id)
        val lib = runCatching { JSONObject(File(d, "meta.json").readText()).getString("libraryName") }.getOrNull() ?: return "" to ""
        return "${d.path}/" to File(lib).name
    }
}

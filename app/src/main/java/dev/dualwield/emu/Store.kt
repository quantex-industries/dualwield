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

    data class Game(val file: File, val system: Sys) {
        val title = when {
            system == Sys.PS4 -> External.ps4(file)["TITLE"]?.trim()?.ifEmpty { null } ?: file.parentFile!!.name
            system == Sys.X360 && file.extension.equals("xex", true) -> cleanTitle(file.parentFile!!.name)
            else -> cleanTitle(file.nameWithoutExtension)
        }
    }

    /** "Some_Game (USA) [!]" becomes "Some Game". */
    fun cleanTitle(name: String): String =
        name.replace(Regex("\\s*[(\\[][^)\\]]*[)\\]]"), "").replace('_', ' ').trim().ifEmpty { name }

    /** The user's star ratings by path. A file of its own, because only the game process writes it. */
    fun ratings(c: Context) = c.getSharedPreferences("ratings", Context.MODE_PRIVATE)!!

    /** Paths of played games with the time, newest first. */
    fun recent(c: Context): Map<String, Long> = prefs(c).getString("recent", "")!!.lines()
        .mapNotNull { l -> l.substringBefore('\t').toLongOrNull()?.let { l.substringAfter('\t') to it } }.toMap()

    fun played(c: Context, file: File) {
        val all = listOf(file.path to System.currentTimeMillis()) + recent(c).filterKeys { it != file.path }.toList()
        prefs(c).edit().putString("recent", all.take(24).joinToString("\n") { "${it.second}\t${it.first}" }).commit()
    }

    fun scan(c: Context): List<Game> {
        val names = setOf("roms", "rom", "games", "emulation")
        val roots = volumes(c).flatMap { v ->
            v.listFiles { f -> f.isDirectory && (f.name.lowercase() in names || Sys.byId(f.name) != null) }?.toList().orEmpty()
        } + extraFolders(c).map(::File)
        return roots.asSequence()
            .flatMap { it.walkTopDown().maxDepth(5).onEnter { d -> !d.name.startsWith(".") && !(d.parentFile?.let { p -> File(p, "eboot.bin").isFile } ?: false) } }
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
    /** ParaLLEl-RDP gives a black or striped picture on the stock Adreno 740 driver and on Turnip 26.0.0 R8; T30 draws it. */
    const val TURNIP_N64 = "turnip_n64"
    const val CUSTOM = "custom"
    private const val CRASHED = "driver_crashed"

    /** An experimental driver that is downloaded from its own project when it is chosen. */
    class Online(val build: String, val date: String, val note: String, val size: Int, val sha256: String) {
        val id = "pvr_$build"
        val name = "FreePVR, $date"
        val url = "https://github.com/freesilicon/mesa/releases/download/freepvr-android-$build/freepvr-volcanic-android-arm64-$build.adpkg.zip"
    }

    /** Open source Mesa drivers for the PowerVR GPUs of the Pixel 10 and Pixel 11. */
    val POWERVR = listOf(
        Online("a6edcbfc", "27 December", "Newest", 10561660, "47b9b73f1fe71015f9a9ab2e04fbc7532ede9f6bc77081851ee7531eb42b0dca"),
        Online("67c04f1b", "26 December", "Older", 10418004, "dce772c425dd79abe630eed863bae81797eecea1cc3163afe35583ae7e62fd56"),
        Online("7a070749", "14 December", "Oldest", 8909804, "d2b91c9d3b93483c3993e6b44c72b7f9c0d8619ef3086a0acf59b24226394db8"),
    )
    const val POWERVR_SDK = 35

    fun isInstalled(c: Context, id: String) = File(dir(c, id), "meta.json").isFile

    /** Downloads a driver, checks that it is exactly the expected file, and installs it. */
    fun download(c: Context, d: Online, progress: (Int) -> Unit) {
        val file = File(c.cacheDir, "${d.id}.zip")
        try {
            val sum = java.security.MessageDigest.getInstance("SHA-256")
            val net = java.net.URL(d.url).openConnection() as java.net.HttpURLConnection
            try {
                net.connectTimeout = 15_000
                net.readTimeout = 30_000
                net.setRequestProperty("User-Agent", "DualWield")
                check(net.responseCode == 200) { "The driver's download page answered with error ${net.responseCode}." }
                net.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(65536)
                        var done = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            done += n
                            check(done <= d.size) { "The download is not the expected driver, so it was not installed." }
                            sum.update(buf, 0, n)
                            out.write(buf, 0, n)
                            progress((done * 100L / d.size).toInt())
                        }
                    }
                }
            } catch (e: java.io.IOException) {
                error("The driver could not be downloaded. Check the internet connection and try again.")
            } finally { net.disconnect() }
            check(sum.digest().joinToString("") { "%02x".format(it) } == d.sha256) { "The download is not the expected driver, so it was not installed." }
            file.inputStream().use { install(c, d.id, it) }
        } finally { file.delete() }
    }

    private fun key(s: Sys?) = if (s == Sys.N64) "driver_n64" else "driver"

    /** N64 has its own choice; every other system shares one. Turnip only drives Adreno, so other GPUs start with their own driver. */
    fun selected(c: Context, s: Sys? = null): String {
        val id = Store.prefs(c).getString(key(s), null) ?: if (s == Sys.N64) TURNIP_N64 else TURNIP
        val fits = when {
            id == CUSTOM -> true
            id.startsWith("pvr_") -> isInstalled(c, id)
            else -> isAdreno()
        }
        return if (fits) id else SYSTEM
    }

    fun select(c: Context, id: String, s: Sys? = null) {
        val crashed = Store.prefs(c).getStringSet(CRASHED, emptySet())!!.filter { (it == Sys.N64.id) != (s == Sys.N64) }.toSet()
        Store.prefs(c).edit().putString(key(s), id).putStringSet(CRASHED, crashed).commit()
    }

    /** After a crash only that system falls back to the system driver, until a driver is chosen again. */
    fun crashed(c: Context, s: Sys) {
        Store.prefs(c).edit().putStringSet(CRASHED, Store.prefs(c).getStringSet(CRASHED, emptySet())!! + s.id).commit()
    }

    private val gpu by lazy { Native.gpuName() }
    fun isAdreno() = gpu.contains(Regex("Adreno.*\\b[67]\\d\\d"))
    /** Pixel 10 and 11, for example. */
    fun isPowerVr() = gpu.contains(Regex("PowerVR|Imagination|\\bIMG\\b|\\b[BCD]X[ETM]P?-", RegexOption.IGNORE_CASE))

    // dlopen refuses libraries on shared storage, so drivers live in private app storage.
    private fun dir(c: Context, id: String) = File(c.filesDir, "drivers/$id")

    fun name(c: Context, id: String): String? = when (id) {
        SYSTEM -> "System driver"
        in POWERVR.map { it.id } -> POWERVR.first { it.id == id }.name
        else -> runCatching { JSONObject(File(dir(c, id), "meta.json").readText()).getString("name") }.getOrNull()
    }

    fun version(c: Context, id: String): String =
        runCatching { JSONObject(File(dir(c, id), "meta.json").readText()).optString("driverVersion") }.getOrNull().orEmpty()

    fun install(c: Context, id: String, input: InputStream) {
        val tmp = dir(c, "$id.tmp").apply { deleteRecursively(); mkdirs() }
        Store.unzip(input) { n -> File(tmp, File(n).name) }
        val lib = runCatching { JSONObject(File(tmp, "meta.json").readText()).getString("libraryName") }.getOrNull()
        if (lib == null || !File(tmp, File(lib).name).isFile) {
            tmp.deleteRecursively()
            error("That file is not a driver package. It must be a .zip with a meta.json and the driver in it.")
        }
        tmp.listFiles()?.forEach { it.setReadOnly() }
        dir(c, id).deleteRecursively()
        check(tmp.renameTo(dir(c, id))) { "The driver could not be installed." }
    }

    /** Directory and library name to load, or two empty strings for the system driver. */
    fun resolve(c: Context, s: Sys): Pair<String, String> {
        val none = "" to ""
        val id = selected(c, s)
        if (id == SYSTEM || s.id in Store.prefs(c).getStringSet(CRASHED, emptySet())!!) return none
        if (id == TURNIP_N64 && Build.VERSION.SDK_INT < 30) return none
        val asset = when (id) { TURNIP -> "turnip.zip"; TURNIP_N64 -> "turnip_n64.zip"; else -> null }
        if (asset != null && name(c, id) == null) c.assets.open(asset).use { install(c, id, it) }
        val d = dir(c, id)
        val lib = runCatching { JSONObject(File(d, "meta.json").readText()).getString("libraryName") }.getOrNull() ?: return none
        return "${d.path}/" to File(lib).name
    }
}

package dev.dualwield.emu

import android.content.Context
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.File
import java.util.zip.ZipFile

/** PS2 BIOS files: recognises them by content, including inside .zip and .7z archives. */
object Bios {
    private const val OPTION = "opt_ps2/armsx2_bios"
    private val SIZES = 4L * 1024 * 1024..8L * 1024 * 1024

    /** [path] is the entry inside an archive, or the file itself. [romver] looks like 0200AC20040614. */
    class Image(val path: String, private val romver: String) {
        val name get() = File(path.replace('\\', '/')).name
        private val retail get() = romver[5] == 'C'
        val label get() = when (romver[4]) {
            'A' -> "USA"; 'E' -> "Europe"; 'J' -> "Japan"; 'H' -> "Asia"; 'C' -> "China"; else -> "Other region"
        } + " v${romver.substring(0, 2).toInt()}.${romver.substring(2, 4)}" + if (retail) "" else " (developer)"
        val date get() = "${romver.substring(6, 10)}-${romver.substring(10, 12)}-${romver.substring(12, 14)}"
        /** Retail consoles first, then by region, newest version first. */
        val order get() = (if (retail) "0" else "1") + "AEJHC".indexOf(romver[4]).let { if (it < 0) 9 else it } +
            (9999 - romver.substring(0, 4).toInt()).toString().padStart(4, '0') + (99999999 - romver.substring(6).toInt())
    }

    /** Walks the ROM directory to its version string; null when this is not a console BIOS. */
    private fun romver(d: ByteArray): String? {
        val reset = "RESET".toByteArray() + ByteArray(5)
        var i = (0..minOf(d.size - 16, 512 * 1024) step 16).firstOrNull { at -> reset.indices.all { d[at + it] == reset[it] } } ?: return null
        var offset = 0L
        while (i + 16 <= d.size && d[i] != 0.toByte()) {
            val name = String(d, i, 10, Charsets.ISO_8859_1).substringBefore('\u0000')
            if (name == "ROMVER") {
                if (offset + 14 > d.size) return null
                return String(d, offset.toInt(), 14, Charsets.ISO_8859_1).takeIf { it.matches(Regex("\\d{4}[A-Z]{2}\\d{8}")) }
            }
            val size = (0..3).fold(0L) { n, b -> n or ((d[i + 12 + b].toLong() and 0xff) shl (8 * b)) }
            offset += (size + 15) and 15L.inv()
            i += 16
        }
        return null
    }

    private fun isArchive(f: File) = f.extension.lowercase() in Sys.ARCHIVES

    /** Calls [visit] with each file of BIOS size until it returns false. */
    private fun each(file: File, visit: (String, () -> ByteArray) -> Boolean) {
        when {
            file.extension.equals("7z", true) -> SevenZFile.builder().setFile(file).get().use { z ->
                for (e in z.entries) if (!e.isDirectory && e.size in SIZES && !visit(e.name) { z.getInputStream(e).use { it.readBytes() } }) return
            }
            isArchive(file) -> ZipFile(file).use { z ->
                for (e in z.entries()) if (!e.isDirectory && e.size in SIZES && !visit(e.name) { z.getInputStream(e).use { it.readBytes() } }) return
            }
            file.length() in SIZES -> visit(file.path) { file.readBytes() }
        }
    }

    fun find(file: File): List<Image> {
        val found = mutableListOf<Image>()
        each(file) { path, read -> romver(read())?.let { found += Image(path, it) }; true }
        return found.sortedBy { it.order }
    }

    /** BIOS files in the folder, ready to use. */
    fun installed(): List<Image> =
        Store.bios.listFiles().orEmpty().filter { it.isFile && !isArchive(it) }.flatMap { runCatching { find(it) }.getOrDefault(emptyList()) }.sortedBy { it.order }

    fun select(c: Context, name: String) { Store.prefs(c).edit().putString(OPTION, name).commit() }
    fun selected(c: Context, all: List<Image>): Image? {
        val name = Store.prefs(c).getString(OPTION, null)
        return all.firstOrNull { it.name == name } ?: all.firstOrNull()
    }

    fun install(c: Context, source: File, image: Image) {
        Store.bios.mkdirs()
        // The core only offers files ending in .bin, and separates option values with "|".
        val out = File(Store.bios, image.name.replace('|', '_').let { if (it.endsWith(".bin", true)) it else "$it.bin" })
        var done = false
        each(source) { path, read -> if (path == image.path) { out.writeBytes(read()); done = true; false } else true }
        check(done) { "The BIOS could not be copied." }
        select(c, out.name)
    }

    /** True once a BIOS is ready. An archive left in the BIOS folder is unpacked first. */
    fun prepare(c: Context): Boolean {
        val ready = installed()
        if (ready.isNotEmpty()) { selected(c, ready)?.let { select(c, it.name) }; return true }
        for (f in Store.bios.listFiles().orEmpty().filter { it.isFile && isArchive(it) }) {
            val image = runCatching { find(f) }.getOrDefault(emptyList()).firstOrNull() ?: continue
            install(c, f, image)
            return true
        }
        return false
    }
}

package dev.dualwield.emu

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Lets iiSU launch DualWield. iiSU only starts emulators named in its own lists, so when the user
 * asks for it this adds DualWield to them, after keeping a copy of the originals.
 */
object Iisu {
    private const val PKG = "dev.dualwield.emu"
    private const val ID = "DUALWIELD"
    private val consoles = mapOf("nds" to Sys.NDS, "gba" to Sys.GBA, "gb" to Sys.GBA, "gbc" to Sys.GBA, "n64" to Sys.N64, "ps2" to Sys.PS2, "switch" to Sys.SWITCH,
        "switch2" to Sys.SWITCH2, "xbox" to Sys.XBOX, "xbox360" to Sys.X360, "ps4" to Sys.PS4)

    private fun entry(s: Sys): JSONObject = JSONObject()
        .put("id", ID)
        .put("name", "DualWield (Standalone)")
        .put("routeType", "uri")
        .put("commands", JSONArray()
            .put(JSONObject().put("description", "DualWield")
                .put("command", "$PKG/.LaunchActivity -a android.intent.action.VIEW -d %ROM_URI% -e system ${s.id}"))
            .put(JSONObject().put("description", "DualWield Path")
                .put("command", "$PKG/.LaunchActivity -e system ${s.id} -e rom %ROM_PATH%")))
        .put("packages", JSONArray().put(PKG))

    private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

    /** Returns the new text and the consoles DualWield was added to. */
    private fun patch(text: String): Pair<String, List<String>> {
        val json = JSONObject(text)
        val done = mutableListOf<String>()
        for (con in json.getJSONArray("consoles").objects()) {
            val s = consoles[con.optString("shortName").lowercase()] ?: continue
            val others = con.optJSONArray("emulators")?.objects().orEmpty().filter { it.optString("id") != ID }
            con.put("emulators", JSONArray(others + entry(s)))
            done += con.optString("longName").ifEmpty { con.getString("shortName") }
        }
        return json.toString(2).replace("\\/", "/") to done
    }

    /** supported_emulators.json is what makes iiSU treat an app as an emulator. */
    private fun patchSupported(text: String): String {
        val others = JSONArray(text).objects().filter { it.optString("name") != "DualWield" }
        return JSONArray(others + JSONObject().put("name", "DualWield").put("packages", JSONArray().put(PKG))).toString(2).replace("\\/", "/")
    }

    /** Every iiSU data folder: the usual one, and those on a storage location the user chose. */
    fun homes(c: Context): List<File> = Store.volumes(c).flatMap { v ->
        listOf(File(v, "Android/media/com.iisulauncher/iiSULauncher")) +
            v.walkTopDown().maxDepth(4).onEnter { it.name != "Android" && !it.name.startsWith(".") }
                .filter { it.isDirectory && it.name.equals("iiSULauncher", true) }
    }.filter { it.isDirectory }.distinctBy { it.canonicalPath }

    private fun find(c: Context): List<File> = homes(c).map { File(it, "Emuladores") }.filter { File(it, "emuladores.json").isFile }

    /** Replaces [file] in one step, so iiSU never sees half a list. */
    private fun replace(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".dualwield")
        try {
            tmp.writeText(text)
            check(tmp.renameTo(file)) { "Could not write ${file.path}" }
        } finally { tmp.delete() }
        check(file.readText() == text) { "Could not write ${file.path}" }
    }

    /** Needs all-files access. */
    fun install(c: Context): String {
        val dirs = find(c)
        if (dirs.isEmpty()) return "iiSU's emulator list was not found. Open iiSU once and finish its setup, then try again."
        val added = linkedSetOf<String>()
        try {
            dirs.forEachIndexed { n, dir ->
                val list = File(dir, "emuladores.json")
                val supported = File(dir, "supported_emulators.json")
                val old = list.readText()
                val (text, names) = patch(old)
                val oldSupported = if (supported.isFile) supported.readText() else null
                val newSupported = oldSupported?.let(::patchSupported)
                val backup = File(Store.root, "iisu-backup/$n").apply { mkdirs() }
                if (PKG !in old) File(backup, list.name).writeText(old)
                if (oldSupported != null && PKG !in oldSupported) File(backup, supported.name).writeText(oldSupported)
                replace(list, text)
                if (newSupported != null) replace(supported, newSupported)
                added += names
            }
        } catch (e: Exception) {
            return "DualWield could not be added to iiSU.\n\n${e.message}"
        }
        if (added.isEmpty()) return "iiSU's emulator list has no DS, Game Boy, N64 or PS2 entry."
        return "DualWield was added to iiSU for: ${added.joinToString()}.\n\nRestart your device so iiSU loads it. " +
            "Then in iiSU, highlight a console, press Select, and open Edit console settings. Under Emulator > Choose Emulator, " +
            "pick DualWield at the bottom of the list, then tap Update Console under Summary.\n\n" +
            "If an iiSU update removes DualWield, press this button again. The original lists are in DualWield/iisu-backup."
    }
}

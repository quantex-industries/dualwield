package dev.dualwield.emu

import android.content.Context
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Lets iiSU launch DualWield. iiSU only starts emulators named in its own list, so this writes
 * copies of that list with DualWield added, for the user to import. iiSU's files are never modified.
 */
object Iisu {
    private const val PKG = "dev.dualwield.emu"
    private const val ID = "DUALWIELD"
    private val consoles = mapOf("nds" to Sys.NDS, "gba" to Sys.GBA, "gb" to Sys.GBA, "gbc" to Sys.GBA, "n64" to Sys.N64, "ps2" to Sys.PS2)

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

    private fun find(c: Context): File? = Store.volumes(c).firstNotNullOfOrNull { v ->
        val usual = File(v, "Android/media/com.iisulauncher/iiSULauncher/Emuladores/emuladores.json")
        if (usual.isFile) usual
        else v.walkTopDown().maxDepth(3).onEnter { it.name != "Android" && !it.name.startsWith(".") }
            .filter { it.isDirectory && it.name.equals("iiSULauncher", true) }
            .map { File(it, "Emuladores/emuladores.json") }.firstOrNull { it.isFile }
    }

    fun export(c: Context): String {
        val src = find(c) ?: return "iiSU's emulator list was not found. Open iiSU once and finish its setup, then try again."
        val (text, added) = runCatching { patch(src.readText()) }.getOrElse {
            return "iiSU's emulator list has a format DualWield does not recognise. Nothing was changed."
        }
        if (added.isEmpty()) return "iiSU's emulator list has no DS, Game Boy, N64 or PS2 entry. Nothing was changed."
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DualWield-iiSU").apply { mkdirs() }
        File(dir, "emuladores.json").writeText(text)
        val supported = File(src.parentFile, "supported_emulators.json")
        val both = supported.isFile && runCatching { File(dir, supported.name).writeText(patchSupported(supported.readText())) }.isSuccess
        return "Ready for: ${added.joinToString()}.\n\nIn iiSU: Settings > iiSU Settings > Updates > Import emuladores.json, then pick\n" +
            "Download/DualWield-iiSU/emuladores.json\n\nThen choose DualWield in each console's settings." +
            (if (both) "\n\nIf iiSU shows DualWield as a normal app, also copy supported_emulators.json from that folder to\n${src.parent}" else "") +
            "\n\niiSU's own files were not changed. Its updates replace the list, so repeat this afterwards."
    }
}

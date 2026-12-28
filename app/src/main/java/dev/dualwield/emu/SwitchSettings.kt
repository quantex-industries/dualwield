package dev.dualwield.emu

import android.app.Activity
import android.content.Context
import java.io.File

/** One setting of the Switch engine. [key] is the engine's own name; names that start with dw_ belong to DualWield. */
class SwitchOption(val key: String, val label: String, val standard: String, val restart: Boolean, val note: String?, val values: List<Pair<String, String>>)

object SwitchSettings {
    private val OFF_ON = listOf("false" to "Off", "true" to "On")
    private fun toggle(key: String, label: String, on: Boolean, restart: Boolean, note: String? = null) = SwitchOption(key, label, on.toString(), restart, note, OFF_ON)
    private fun choice(key: String, label: String, standard: Int, restart: Boolean, note: String?, vararg v: Pair<Int, String>) =
        SwitchOption(key, label, standard.toString(), restart, note, v.map { it.first.toString() to it.second })

    const val ASPECT = "aspect_ratio"
    const val BOOST = "dw_boost"
    const val SUSTAINED = "dw_sustained"
    const val UPDATES = "dw_updates"
    const val PREPARE = "dw_prepare"

    val groups: List<Pair<String, List<SwitchOption>>> = listOf(
        "Picture" to listOf(
            choice("resolution_setup", "Resolution", 3, true, "Multiplies the game's own resolution. Lower is faster.",
                0 to "0.25x", 1 to "0.5x", 2 to "0.75x", 3 to "1x", 4 to "1.25x", 5 to "1.5x", 6 to "2x", 7 to "3x"),
            choice("use_docked_mode", "Console mode", 0, true, "Docked games draw at up to 1080p, which needs a much faster GPU.", 0 to "Handheld (720p)", 1 to "Docked (1080p)"),
            choice(ASPECT, "Screen shape", -1, false, "Fill screen stretches games that have no wide view patch.",
                -1 to "Follow Widescreen", 4 to "Fill screen", 0 to "16:9", 2 to "21:9", 3 to "16:10", 1 to "4:3"),
            choice("scaling_filter", "Upscaling", 1, false, "How the finished picture is enlarged to the screen.",
                0 to "Sharp pixels", 1 to "Bilinear", 2 to "Bicubic", 3 to "Gaussian", 4 to "Lanczos", 5 to "ScaleForce", 6 to "AMD FSR", 7 to "Area"),
            choice("fsr_sharpening_slider", "FSR sharpness", 25, false, "Only used with AMD FSR.", 0 to "0%", 25 to "25%", 50 to "50%", 75 to "75%", 100 to "100%", 150 to "150%"),
            choice("anti_aliasing", "Edge smoothing", 0, false, null, 0 to "Off", 1 to "FXAA", 2 to "SMAA, slower"),
            choice("max_anisotropy", "Texture sharpness", 1, true, "Anisotropic filtering, for ground and walls seen at an angle.",
                8 to "Off, fastest", 1 to "As the game asks", 0 to "Automatic", 2 to "2x", 3 to "4x", 4 to "8x", 5 to "16x"),
        ),
        "Speed" to listOf(
            toggle("use_asynchronous_gpu_emulation", "Separate graphics thread", false, true, "The processor no longer waits for the graphics. Often much faster, but some games glitch or crash."),
            toggle("use_asynchronous_shaders", "Build shaders in the background", false, false, "Fewer stutters. New objects can be missing for a moment."),
            toggle("async_presentation", "Separate display thread", false, true, "Can be faster. May show glitches."),
            choice("cpu_backend", "Processor", 1, true, null, 1 to "Native, fastest", 0 to "Translated, more compatible"),
            choice("fast_cpu_time", "Processor overclock", 0, true, "Helps games that slow down in busy scenes. Uses more power.", 0 to "Off", 1 to "1.7 GHz", 2 to "2 GHz"),
            choice("fast_gpu_time", "Fast graphics time", 1, true, "Tells games the graphics chip is fast, so they do not lower their resolution. Off can be faster in games with changing resolution.",
                0 to "Off", 1 to "Medium", 2 to "High"),
            toggle("skip_cpu_inner_invalidation", "Skip cache checks", false, true, "Less work for the processor. Can cause glitches or crashes."),
            toggle("use_disk_shader_cache", "Keep shaders on storage", true, true, "Leave this on. Games stutter less the second time."),
            toggle(PREPARE, "Prepare all shaders (test)", false, true, "Works once, at the next start of a game: builds likely shaders from its files, so some new places stutter less. It learns from what you played, so play a while first, and run it again later. Takes a few minutes and about 100 MB for each game. You can stop it at any time."),
            choice("use_vsync", "Vertical sync", 2, true, "Mailbox has less delay, if the driver supports it.", 2 to "On", 1 to "Mailbox", 0 to "Off", 3 to "Relaxed"),
            choice("frame_pacing_mode", "Frame pacing", 0, true, null, 0 to "Automatic", 1 to "30 fps", 2 to "60 fps", 3 to "90 fps", 4 to "120 fps"),
            toggle(BOOST, "Performance hints", true, true, "Asks Android to keep the emulator on fast cores while a game runs below full speed. Needs Android 12."),
            toggle(SUSTAINED, "Steady speed", false, true, "Holds a lower clock that the device can keep up, for long sessions. Only on devices that support it."),
        ),
        "Accuracy" to listOf(
            choice("gpu_accuracy", "Graphics accuracy", 0, false, "Raise this when effects, lights or shadows are wrong.", 0 to "Low, fastest", 1 to "Medium", 2 to "High"),
            choice("dma_accuracy", "Memory copies", 0, false, null, 0 to "Standard", 1 to "Fast, unsafe", 2 to "Safe, slower"),
            choice("cpu_accuracy", "Processor accuracy", 0, true, "Used only with the translated processor.", 0 to "Automatic", 1 to "Accurate", 2 to "Unsafe, faster", 3 to "Paranoid, very slow"),
            toggle("use_reactive_flushing", "Exact memory flushing", false, true, "Fixes some missing lights and pictures. Slower."),
            toggle("sync_memory_operations", "Sync memory operations", false, false, "Fixes some Unreal Engine games. Slower."),
            toggle("enable_buffer_history", "Buffer history", false, true, null),
            toggle("fix_bloom_effects", "Reduce bloom", false, true, "For games that look blurry or far too bright."),
            toggle("emulate_bgr565", "Swap 16-bit colours", false, true, "For games with inverted colours or odd shadows."),
            toggle("rescale_hack", "Old scaling method", true, true, "Used when the resolution is not 1x."),
            toggle("disable_buffer_reorder", "Keep buffer order", false, true, null),
        ),
        "Graphics driver" to listOf(
            choice("dyna_state", "Dynamic state", 0, true, "Higher levels build fewer shaders, if the driver handles them well. Saved shaders only fit the level they were made with, so a change means that all are built again.", 0 to "Off", 1 to "Level 1", 2 to "Level 2", 3 to "Level 3"),
            toggle("vertex_input_dynamic_state", "Dynamic vertex input", false, true, "Can reduce stutter. Depends on the driver. Saved shaders do not fit after a change, so all are built again."),
            choice("accelerate_astc", "Compressed textures", 1, true, "Where ASTC textures are unpacked.", 1 to "Graphics chip", 0 to "Processor, slow", 2 to "Processor, in the background"),
            choice("nvdec_emulation", "Videos", 2, true, null, 2 to "Graphics chip", 1 to "Processor", 0 to "Off"),
            choice("vram_usage_mode", "Graphics memory", 0, true, null, 0 to "Careful", 1 to "Use more"),
            toggle("use_optimized_vertex_buffers", "Fast vertex buffers", false, true, "Only for Mesa Turnip 26 or newer and Qualcomm drivers. Others can crash."),
            toggle("force_max_clock", "Keep the GPU at full clock", false, true, "Adreno only. Uses more power."),
        ),
        "Console" to listOf(
            choice("language_index", "Language", 1, true, null, 1 to "English (US)", 12 to "English (UK)", 5 to "Spanish", 14 to "Spanish (Latin America)", 2 to "French", 13 to "French (Canada)", 3 to "German",
                4 to "Italian", 8 to "Dutch", 9 to "Portuguese", 17 to "Portuguese (Brazil)", 10 to "Russian", 18 to "Polish", 0 to "Japanese", 7 to "Korean", 15 to "Chinese (simplified)", 16 to "Chinese (traditional)", 19 to "Thai"),
            choice("region_index", "Region", 1, true, null, 1 to "USA", 2 to "Europe", 0 to "Japan", 3 to "Australia", 4 to "China", 5 to "Korea", 6 to "Taiwan"),
            choice("memory_layout_mode", "Console memory", 0, true, "More than 4 GB is only for mods that need it.", 0 to "4 GB", 1 to "6 GB", 2 to "8 GB"),
            toggle(UPDATES, "Use game updates", true, true, "Loads the update and DLC files that are next to a game."),
        ),
    )
    val all = groups.flatMap { it.second }

    /** Presets change only what they name; everything else that they cover goes back to standard. */
    private val PRESETS = listOf(
        "Fastest" to mapOf("resolution_setup" to "2", "use_asynchronous_gpu_emulation" to "true", "use_asynchronous_shaders" to "true", "async_presentation" to "true", "max_anisotropy" to "8"),
        "Balanced" to mapOf("use_asynchronous_shaders" to "true"),
        "Standard" to emptyMap(),
        "Best picture" to mapOf("use_docked_mode" to "1", "gpu_accuracy" to "1", "scaling_filter" to "6", "max_anisotropy" to "5"),
    )
    private val COVERED = PRESETS.flatMap { it.second.keys }.toSet() + "cpu_backend"

    private fun name(key: String) = "opt_${(if (Switch.second) Sys.SWITCH2 else Sys.SWITCH).id}/$key"
    fun value(c: Context, o: SwitchOption) = Store.prefs(c).getString(name(o.key), null)?.takeIf { v -> o.values.any { it.first == v } } ?: o.standard
    fun value(c: Context, key: String) = value(c, all.first { it.key == key })
    fun on(c: Context, key: String) = value(c, key) == "true"
    fun set(c: Context, key: String, v: String) = set(c, all.first { it.key == key }, v)
    private fun set(c: Context, o: SwitchOption, v: String) {
        Store.prefs(c).edit().putString(name(o.key), v).commit()
        Logs.add("Setting ${o.key} = $v")
    }

    /** How a menu is shown. In a game the menus also pause it. */
    fun interface Opener { fun open(title: String, items: List<MenuItem>, subtitle: String?, selected: Int) }

    /** [changed] is told about each new value. */
    class Menu(private val a: Activity, private val opener: Opener, private val back: (() -> Unit)?, private val changed: (SwitchOption, String) -> Unit) {
        fun top(selected: Int = 0) {
            val current = PRESETS.firstOrNull { (_, p) -> all.filter { it.key in COVERED }.all { value(a, it) == (p[it.key] ?: it.standard) } }?.first ?: "Custom"
            val items = mutableListOf(MenuItem("Preset", current, "fast") { presets(current) })
            groups.forEachIndexed { i, (name, options) ->
                val n = options.count { value(a, it) != it.standard }
                items += MenuItem(name, if (n > 0) "$n changed" else null, listOf("picture", "fast", "check", "driver", "chip")[i]) { group(i) }
            }
            items += MenuItem("Reset all to standard", null, "restart") { for (o in all) put(o, o.standard); top() }
            back?.let { items += MenuItem("Back", null, null, it) }
            opener.open(if (Switch.second) "Switch 2 settings" else "Switch settings", items, "Settings marked with * apply the next time a game starts.", selected)
        }

        private fun put(o: SwitchOption, v: String) { if (value(a, o) != v) { set(a, o, v); changed(o, v) } }

        private fun presets(current: String) = opener.open("Preset", PRESETS.map { (name, p) ->
            MenuItem(name, null, if (name == current) "check" else null) {
                for (o in all) if (o.key in COVERED) put(o, p[o.key] ?: o.standard)
                top()
            }
        } + MenuItem("Back", null, null) { top() }, "Fastest draws at 0.75x with a separate graphics thread, which some games do not like. If one glitches or crashes, use Balanced.", maxOf(0, PRESETS.indexOfFirst { it.first == current }))

        private fun group(g: Int, selected: Int = 0) {
            val (name, options) = groups[g]
            opener.open(name, options.mapIndexed { i, o ->
                val now = value(a, o)
                MenuItem(o.label + if (o.restart) " *" else "", o.values.first { it.first == now }.second) { values(g, i, o, now) }
            } + MenuItem("Back", null, null) { top(g + 1) }, null, selected)
        }

        private fun values(g: Int, i: Int, o: SwitchOption, now: String) = opener.open(o.label, o.values.map { (v, label) ->
            MenuItem(label, if (v == o.standard) "Standard" else null, if (v == now) "check" else null) { put(o, v); group(g, i) }
        }, o.note, o.values.indexOfFirst { it.first == now })
    }
}

/**
 * Mods live in system/switch/load/<title id>/<name>, where the engine applies all it finds. Ones that are
 * switched off are kept in load-off.
 */
object SwitchMods {
    private val on get() = File(Switch.dir, "load")
    private val off get() = File(Switch.dir, "load-off")
    private val known get() = File(Switch.dir, "games.tsv")
    private val ID = Regex("(?<![0-9A-Fa-f])(01[0-9A-Fa-f]{11}000)(?![0-9A-Fa-f])")
    private val PARTS = setOf("exefs", "romfs", "romfslite", "cheats")
    private const val OWN = "DualWield wide view"

    data class Mod(val id: String, val name: String, val enabled: Boolean)

    /** Title id to name, of the games that were started so far. */
    fun games(from: File = known): Map<String, String> = runCatching { from.readLines().filter { '\t' in it }.associate { it.substringBefore('\t') to it.substringAfter('\t') } }.getOrDefault(emptyMap())

    fun remember(id: String, title: String) {
        val all = games()
        if (all[id] != title) known.writeText((all + (id to title)).entries.joinToString("") { "${it.key}\t${it.value}\n" })
    }

    fun list(): List<Mod> = listOf(on to true, off to false).flatMap { (dir, enabled) ->
        dir.listFiles { f -> f.isDirectory }.orEmpty().flatMap { g -> g.listFiles { f -> f.isDirectory && f.name != OWN }.orEmpty().map { Mod(g.name, it.name, enabled) } }
    }.sortedWith(compareBy({ it.id }, { it.name.lowercase() }))

    private fun dir(m: Mod, enabled: Boolean) = File(File(if (enabled) on else off, m.id), m.name)

    fun toggle(m: Mod) {
        val to = dir(m, !m.enabled)
        to.parentFile!!.mkdirs(); to.deleteRecursively()
        check(dir(m, m.enabled).renameTo(to)) { "The mod could not be changed." }
    }

    fun remove(m: Mod) { dir(m, m.enabled).deleteRecursively() }

    /** The title id that a file names, or null if the user has to say which game it is for. */
    fun findId(file: File): String? {
        ID.find(file.name)?.let { return it.value.uppercase() }
        if (isZip(file)) {
            var id: String? = null
            file.inputStream().use { i -> Store.unzip(i) { p -> if (id == null) id = ID.find(p)?.value; null } }
            return id?.uppercase()
        }
        return ID.find(file.readText())?.value?.uppercase()
    }

    private fun isZip(f: File) = f.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code }

    /** Returns what was added. A pack often has versions that exclude each other, so then all start switched off. */
    fun install(file: File, id: String): String {
        val own = file.nameWithoutExtension.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().ifEmpty { "Mod" }
        val tmp = File(Switch.dir, "import-mod").apply { deleteRecursively(); mkdirs() }
        try {
            if (isZip(file)) file.inputStream().use { i -> Store.unzip(i) { path ->
                val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
                val at = parts.indexOfFirst { it.lowercase() in PARTS }
                if (".." in parts) null
                else if (at < 0) parts.last().takeIf { it.endsWith(".pchtxt", true) || it.endsWith(".ips", true) }?.let { File(tmp, "$own/exefs/$it").also { f -> f.parentFile!!.mkdirs() } }
                else {
                    val name = parts.getOrNull(at - 1)?.takeIf { !ID.matches(it) } ?: own
                    File(tmp, (listOf(name, parts[at].lowercase()) + parts.drop(at + 1)).joinToString("/")).also { it.parentFile!!.mkdirs() }
                }
            } } else {
                check(file.extension.lowercase() in setOf("pchtxt", "ips")) { "DualWield accepts mods as .zip, .pchtxt or .ips." }
                file.copyTo(File(tmp, "$own/exefs/${file.name}"))
            }
            val mods = tmp.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }
            check(mods.isNotEmpty()) { "That file holds no mod with an exefs, romfs or cheats folder." }
            for (m in mods) {
                for (d in listOf(on, off)) File(d, "$id/${m.name}").deleteRecursively()
                val to = File(if (mods.size == 1) on else off, "$id/${m.name}")
                to.parentFile!!.mkdirs()
                check(m.renameTo(to)) { "The mod could not be stored." }
            }
            return if (mods.size == 1) "${mods[0].name} was added and switched on." else "${mods.size} mods were added. Choose the ones to switch on."
        } finally { tmp.deleteRecursively() }
    }

    // ------------------------------------------------------------ wide view

    /** Where a game keeps its aspect ratio: version, build id, address. Found by Fl4sh_ and StevensND. */
    private class Wide(val version: String, val build: String, val address: String)
    private val WIDE = mapOf("010015100B514000" to listOf(
        Wide("1.0.0", "CD6E42AEE7934F4D8393CD43893AE25EDC83D338", "029B5FE8"),
        Wide("1.0.1", "F91868B88F60D3D59009DB3389FDE314A6A32FCD", "029B5108"),
    ))

    fun hasWide(id: String) = id in WIDE
    fun hasWide(id: String, version: String) = WIDE[id].orEmpty().any { it.version == version }

    /** Writes or removes DualWield's own patch, which makes the game draw exactly the shape of this screen. */
    fun setWide(id: String, aspect: Float?) {
        val dir = File(on, "$id/$OWN")
        dir.deleteRecursively()
        val all = WIDE[id] ?: return
        if (aspect == null) return
        val bits = java.lang.Integer.reverseBytes(java.lang.Float.floatToIntBits(aspect))
        File(dir, "exefs").mkdirs()
        for (w in all) File(dir, "exefs/${w.version}.pchtxt").writeText(
            "@nsobid-${w.build}\n\n@flag offset_shift 0x100\n\n@enabled\n${w.address} ${"%08X".format(bits)}\n@stop\n")
    }
}

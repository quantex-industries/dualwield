package dev.dualwield.emu

import java.io.File

/**
 * Order matches enum System in host.cpp. Folder names follow iiSU and ES-DE, where the
 * console's short name is its ROM folder.
 */
enum class Sys(
    val id: String, val label: String, val core: String,
    val extensions: Set<String>, val folders: Set<String>, val defaults: Map<String, String>,
) {
    NDS("nds", "Nintendo DS", "melondsds", setOf("nds", "dsi", "ids"),
        setOf("nds", "ds", "ndsj", "ndsu", "dsj", "dsu", "nintendo ds", "nintendods", "nintendo - nintendo ds"),
        mapOf(
            // One top/bottom frame; the presenter splits it across the two physical screens.
            "melonds_number_of_screen_layouts" to "1",
            "melonds_screen_layout1" to "top-bottom",
            "melonds_screen_gap" to "0",
            "melonds_touch_mode" to "touch",
            "melonds_show_cursor" to "disabled",
            "melonds_show_current_layout" to "disabled",
            // These create multi-gigabyte images on first boot; only some homebrew needs them.
            "melonds_homebrew_sdcard" to "disabled",
            "melonds_dsi_sdcard" to "disabled",
            "melonds_render_mode" to "software",
            "melonds_threaded_renderer" to "enabled",
            "melonds_jit_enable" to "enabled",
        )),
    GBA("gba", "Game Boy Advance", "mgba", setOf("gba", "agb", "gb", "gbc"),
        setOf("gba", "gbaj", "gbau", "gameboyadvance", "gb", "gbj", "gbu", "gameboy", "gbc", "gbcj", "gbcu", "gameboycolor",
            "game boy", "game boy color", "game boy advance", "gameboy advance", "nintendo - game boy advance"), mapOf()),
    N64("n64", "Nintendo 64", "mupen64plus_next_gles3", setOf("n64", "z64", "v64"),
        setOf("n64", "n64j", "n64u", "nintendo 64", "nintendo64", "nintendo - nintendo 64"),
        mapOf(
            "mupen64plus-rdp-plugin" to "parallel",      // Vulkan renderer
            "mupen64plus-rsp-plugin" to "parallel|cxd4", // it needs a low-level RSP
            "mupen64plus-cpucore" to "dynamic_recompiler",
            "mupen64plus-parallel-rdp-upscaling" to "2x",
        )),
    PS2("ps2", "PlayStation 2", "armsx2", setOf("iso", "chd", "cso", "zso", "ciso", "gz", "bin", "img", "mdf", "nrg", "dump", "m3u", "elf"),
        setOf("ps2", "playstation 2", "playstation2", "sony - playstation 2"),
        mapOf(
            "armsx2_renderer" to "Vulkan",
            "armsx2_upscale" to "2x",
            "armsx2_fast_boot" to "enabled",
        )),
    /** Has its own engine instead of a libretro core; see SwitchEngine for its options. */
    SWITCH("switch", "Switch", "", setOf("nsp", "xci", "nro"),
        setOf("switch", "nintendo switch", "nintendoswitch", "ns", "nx", "nintendo - nintendo switch"), mapOf());

    companion object {
        val ARCHIVES = setOf("zip", "7z")

        fun byId(id: String?): Sys? {
            val k = id?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.id == k || k in it.folders }
        }

        /** Disc images are ambiguous (PSP, GameCube, ...), so they count as PS2 only inside a PS2 folder. */
        fun detect(file: File): Sys? {
            val ext = file.extension.lowercase()
            val folder = generateSequence(file.parentFile) { it.parentFile }.take(4)
                .firstNotNullOfOrNull { byId(it.name) }
            if (ext in ARCHIVES) return folder?.takeIf { it != PS2 && it != SWITCH }
            if (ext in SWITCH.extensions) return if (Switch.isAddOn(file)) null else SWITCH
            entries.firstOrNull { it != PS2 && ext in it.extensions }?.let { return it }
            return if (folder == PS2 && ext in PS2.extensions) PS2 else null
        }

        /** For files a frontend hands over explicitly: looks inside archives and accepts any disc image as PS2. */
        fun detectForLaunch(file: File): Sys? {
            detect(file)?.let { return it }
            val ext = file.extension.lowercase()
            if (ext in ARCHIVES) return runCatching {
                Store.archiveNames(file).firstNotNullOfOrNull { n ->
                    val x = n.substringAfterLast('.', "").lowercase()
                    entries.firstOrNull { it != PS2 && it != SWITCH && x in it.extensions }
                }
            }.getOrNull()
            return if (ext in PS2.extensions) PS2 else null
        }
    }
}

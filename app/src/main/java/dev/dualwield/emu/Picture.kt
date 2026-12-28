package dev.dualwield.emu

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import java.io.File
import java.io.RandomAccessFile

/** How one screen shows both screens of a DS game. The order matches enum DsLayout in host.cpp. */
enum class DsLayout(val label: String) { SIDE("Side by side"), STACKED("Stacked"), LARGE("Large and small"), BLEND("Blended"), ONE("One screen") }

/**
 * The two picture settings shared by every system.
 *
 * Widescreen fills the screen. The picture is stretched to it, and where a code or patch exists the game also draws
 * a wider view, so shapes keep their proportions: PS2 through the patches inside the core, N64 and DS through
 * assets/widescreen.tsv. Everything else (2D games, GBA, games without a code) is only stretched.
 *
 * Match screen draws N64 and PS2 games at about the screen's own resolution. DS and GBA cores draw at the console's
 * resolution only, so there it just scales the pixels to exact screen size.
 */
object Picture {
    val CORNERS = listOf("Bottom right", "Bottom left", "Top right", "Top left")
    val SIZES = listOf("Small", "Medium", "Large")
    fun ds(c: Context) = DsLayout.entries[Store.prefs(c).getInt("ds_layout", 0).coerceIn(0, DsLayout.entries.size - 1)]
    fun dsCorner(c: Context) = Store.prefs(c).getInt("ds_corner", 0).coerceIn(0, 3)
    fun dsSize(c: Context) = Store.prefs(c).getInt("ds_size", 1).coerceIn(0, 2)
    fun set(c: Context, key: String, v: Int) { Store.prefs(c).edit().putInt(key, v).commit() }

    /** The library as covers to flick through while the screen is sideways. With two screens, only if the user wants it. */
    fun coverFlow(c: Context, two: Boolean) = Store.prefs(c).getBoolean("cover_flow", !two)
    fun setCoverFlow(c: Context, on: Boolean) = Store.prefs(c).edit().putBoolean("cover_flow", on).commit()

    fun wide(c: Context) = Store.prefs(c).getBoolean("widescreen", true)
    fun match(c: Context) = Store.prefs(c).getBoolean("match_screen", true)
    fun setWide(c: Context, on: Boolean) { Store.prefs(c).edit().putBoolean("widescreen", on).commit() }
    fun setMatch(c: Context, on: Boolean) { Store.prefs(c).edit().putBoolean("match_screen", on).commit() }

    /** Core options for the current settings. Options the user changed for a system are left out. */
    fun options(c: Context, s: Sys): Map<String, String> {
        val wide = wide(c)
        val o = when (s) {
            Sys.PS2 -> mapOf(
                "armsx2_widescreen_patches" to if (wide) "enabled" else "disabled",
                "armsx2_aspect_ratio" to if (wide) "16:9" else "Auto 4:3/3:2",
                // PS2 games draw about 448 lines.
                "armsx2_upscale" to if (match(c)) "${((lines(c, s) + 447) / 448).coerceIn(1, 4)}x" else s.defaults["armsx2_upscale"]!!)
            Sys.N64 -> mapOf(
                // Most games leave a few black lines around the picture that a TV used to hide.
                "mupen64plus-parallel-rdp-overscan" to if (wide) "8" else "0",
                // 240 lines each; the core offers 1, 2, 4 and 8. 8x is far more than any handheld screen shows.
                "mupen64plus-parallel-rdp-upscaling" to if (!match(c)) s.defaults["mupen64plus-parallel-rdp-upscaling"]!!
                    else if (lines(c, s) >= 960) "4x" else "2x")
            Sys.GBA -> mapOf("mgba_sgb_borders" to if (wide) "OFF" else "ON")
            Sys.XBOX -> mapOf(
                "hakux_screen_format" to if (wide) "auto" else "normal",
                // Xbox games draw 480 lines. More than 2x is left to the user, because it costs much speed.
                "hakux_render_scale" to if (match(c) && lines(c, s) >= 960) "2" else "1")
            Sys.NDS, Sys.SWITCH, Sys.SWITCH2, Sys.X360, Sys.PS4 -> emptyMap()
        }
        val own = Store.prefs(c).all.keys
        return o.filterKeys { "opt_${s.id}/$it" !in own }
    }

    /** Height in landscape of the screen the game is on. */
    private fun lines(c: Context, s: Sys): Int {
        val m = c.getSystemService(DisplayManager::class.java)
        val lower = if (!Store.prefs(c).getBoolean("swap_${s.id}", false)) null
            else m.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
        val mode = (lower ?: m.getDisplay(Display.DEFAULT_DISPLAY)).mode
        return minOf(mode.physicalWidth, mode.physicalHeight)
    }

    /** The code that gives this exact game (region and revision) a wider view, or null. */
    fun wideCode(c: Context, game: File, s: Sys): String? {
        val key = runCatching { if (s == Sys.NDS) dsKey(game) else if (s == Sys.N64) n64Key(game) else null }.getOrNull() ?: return null
        val start = "${s.id}\t$key\t"
        return c.assets.open("widescreen.tsv").bufferedReader().useLines { l -> l.firstOrNull { it.startsWith(start) } }?.substring(start.length)
    }

    private fun header(f: File, size: Int) = RandomAccessFile(f, "r").use { r -> ByteArray(size).also(r::readFully) }

    private fun dsKey(f: File): String {
        val h = header(f, 0x20)
        return String(h, 0x0C, 4, Charsets.US_ASCII) + "-" + h[0x1E]
    }

    /** Dumps come in three byte orders; the first byte of a cartridge is 80. */
    private fun n64Key(f: File): String? {
        val h = header(f, 0x18)
        val flip = when (h[0].toInt() and 0xFF) { 0x80 -> 0; 0x37 -> 1; 0x40 -> 3; else -> return null }
        return (0x10 until 0x18).joinToString("") { "%02X".format(h[it xor flip]) }
    }
}

package dev.dualwield.emu

import android.app.Activity

/** The options of the Xbox core that are worth choosing before a game starts. The menu in a game lists all of them. */
class XboxSettings(private val a: Activity, private val open: SwitchSettings.Opener) {
    /** Without a [standard], DualWield decides, see [Picture]. */
    private class Option(val key: String, val label: String, val note: String?, val standard: String?, vararg val values: Pair<String, String>)

    private val all = listOf(
        Option("hakux_render_scale", "Resolution", "Automatic follows Match screen resolution. Higher is sharper and slower.", null,
            "1" to "1x, fastest", "2" to "2x", "3" to "3x", "4" to "4x"),
        Option("hakux_accuracy_level", "Graphics accuracy", "Raise this when effects or colours are wrong.", "custom",
            "potato" to "Low, fastest", "medium" to "Medium", "high" to "High, slower", "custom" to "Standard"),
        Option("hakux_audio_processing", "Sound effects", "Simple is faster, but leaves out echo and other effects.", "auto",
            "auto" to "Automatic", "fast" to "Simple", "dsp" to "Full"),
        Option("hakux_frame_pace", "Less input delay", "Keeps the game from running ahead of the picture.", "disabled",
            "disabled" to "Off", "2" to "On", "1" to "Strongest, can be slower"),
        Option("hakux_language", "Language", "For games that have it.", "auto", "auto" to "Automatic", "english" to "English", "spanish" to "Spanish",
            "french" to "French", "german" to "German", "italian" to "Italian", "portuguese" to "Portuguese", "japanese" to "Japanese",
            "korean" to "Korean", "chinese" to "Chinese (traditional)"),
        Option("hakux_video_region", "TV region", null, "auto", "auto" to "Automatic", "ntsc-m" to "Americas", "ntsc-j" to "Japan", "pal" to "Europe"),
    )

    private fun name(o: Option) = "opt_${Sys.XBOX.id}/${o.key}"
    private fun now(o: Option) = Store.prefs(a).getString(name(o), null) ?: o.standard

    fun top(selected: Int = 0) = open.open("Xbox settings", all.mapIndexed { i, o ->
        MenuItem(o.label, o.values.firstOrNull { it.first == now(o) }?.second ?: "Automatic") { values(i, o) }
    } + MenuItem("Close", null, null) {}, "They apply the next time a game starts.", selected)

    private fun values(i: Int, o: Option) {
        val choices = (if (o.standard == null) listOf(null to "Automatic") else emptyList()) + o.values
        open.open(o.label, choices.map { (v, label) ->
            MenuItem(label, null, if (v == now(o)) "check" else null) {
                Store.prefs(a).edit().apply { if (v == o.standard) remove(name(o)) else putString(name(o), v) }.commit()
                Logs.add("Setting ${o.key} = ${v ?: "automatic"}")
                top(i)
            }
        }, o.note, maxOf(0, choices.indexOfFirst { it.first == now(o) }))
    }
}

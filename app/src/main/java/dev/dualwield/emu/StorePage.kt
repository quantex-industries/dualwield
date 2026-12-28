package dev.dualwield.emu

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.net.Uri
import android.view.Display
import android.widget.Toast

/** Sites with free games by hobby developers. Only ones that do not offer copies of commercial games. */
private class Site(val name: String, val note: String, val icon: String, val url: String)
private val SITES = listOf(
    Site("Homebrew Hub", "Game Boy, GBA", "handheld", "https://hh.gbdev.io/search/?platform=GBA"),
    Site("Universal-DB", "Nintendo DS", "handheld", "https://db.universal-team.net/ds/category/game"),
    Site("N64brew", "Nintendo 64", "gamepad", "https://n64brew.dev/wiki/Homebrew_Projects"),
)

/**
 * What DualWield can really install, and links. [update] checks for an update of the app. [drivers] opens the choice of the
 * graphics driver, for N64 or for all other systems (null). Both are null while a game runs, because they only work without one.
 */
fun GuideBuilder.storePage(a: Activity, update: (() -> Unit)?, drivers: ((Sys?) -> Unit)?) {
    if (update != null || drivers != null) heading("For DualWield")
    if (update != null) {
        val new = Notices.all(a).firstOrNull { it.kind == Notices.Kind.UPDATE }?.data
        row(MenuItem(if (new != null) "Update DualWield" else "Check for an update", if (new != null) "Version $new" else "You have ${Update.version(a)}", "download", update))
    }
    if (drivers != null) {
        row(MenuItem("Graphics driver", driverName(a, null), "driver") { drivers(null) })
        row(MenuItem("N64 graphics driver", driverName(a, Sys.N64), "driver") { drivers(Sys.N64) })
    }
    if (update == null && drivers == null) note("Quit the game to install updates and graphics drivers.")
    heading("Free homebrew games")
    for (s in SITES) row(MenuItem(s.name, s.note, s.icon) { browse(a, s.url) })
    note("Made by hobby developers. These sites open in your browser and are not part of DualWield. Put the games you download in your games folder.")
}

private fun driverName(a: Activity, s: Sys?) = Driver.selected(a, s).let { id ->
    // The bundled ones have no name before their first use.
    Driver.name(a, id) ?: if (id == Driver.TURNIP || id == Driver.TURNIP_N64) "Mesa Turnip" else "System driver"
}

/** On the main screen, also if the guide is on the lower one. */
private fun browse(a: Activity, url: String) {
    val on = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
    runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), on) }
        .onFailure { Toast.makeText(a, "No browser was found", Toast.LENGTH_SHORT).show() }
}

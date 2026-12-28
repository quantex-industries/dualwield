package dev.dualwield.emu

import android.app.Activity
import java.io.File

/**
 * The first page of the guide: home, the library and the games played last, and the row of symbols at the bottom.
 * [playing]: the game that waits behind the guide.
 */
fun GuideBuilder.homePage(a: Activity, playing: File?, home: () -> Unit, library: () -> Unit, open: (Store.Game) -> Unit) {
    row(MenuItem("Home", null, "home", home))
    row(MenuItem("My games", null, "shelf", library))
    val alive = playing ?: LaunchActivity.running(a)
    val last = Store.recent(a).entries.sortedByDescending { it.value }.asSequence().map { File(it.key) }.filter { it.isFile }
        .mapNotNull { f -> Sys.detectForLaunch(f)?.let { Store.Game(f, it) } }.take(4).toList()
    for (g in last) game(g, if (g.file == alive) "Playing" else null) { open(g) }
}

package dev.dualwield.emu

import android.app.Activity
import java.io.File

/**
 * The first page of the guide: home, the library and the games played last, and the row of symbols at the bottom.
 * [playing]: the game that waits behind the guide.
 */
fun GuideBuilder.homePage(a: Activity, playing: File?, s: HomeState, home: () -> Unit, library: () -> Unit, open: (Store.Game) -> Unit) {
    row(MenuItem("Home", null, "home", home))
    row(MenuItem("My games", null, "shelf", library))
    val alive = playing ?: LaunchActivity.running(a)
    val last = Store.recent(a).entries.sortedByDescending { it.value }.asSequence().map { File(it.key) }.filter { it.isFile }
        .mapNotNull { f -> Sys.detectForLaunch(f)?.let { Store.Game(f, it) } }.take(4).toList()
    for (g in last) game(g, if (g.file == alive) "Playing" else null) { open(g) }
    val news = Notices.unread(a)
    dock(listOf(
        MenuItem("Notifications", if (news > 0) "$news" else null, "bell") { page("Notifications") { notificationsPage(a, s.notice) } },
        MenuItem("DW Pass", null, "pass") { page("DW Pass") { passPage(a, s.pass, s.games, s.now, open) } },
        MenuItem("Store", null, "store") { page("Store") { storePage(a, s.update, s.drivers) } },
        MenuItem("Search", null, "search") { page("Search") { searchPage(a, s.search, s.games, open) } },
        MenuItem("Volume", null, "volume") { page("Volume") { volumePage(a) } },
    ))
}

/** What the pages behind the row of symbols need from the screen that the guide is on. One for each time the guide opens. */
class HomeState(val now: Store.Game?, val games: () -> List<Store.Game>?, val update: (() -> Unit)?, val drivers: ((Sys?) -> Unit)?, val notice: (Notices.Notice) -> Unit) {
    val pass = PassState()
    val search = SearchState()
}

/** Where a notification leads inside the guide. */
fun PauseGuide.follow(n: Notices.Notice) = when (n.kind) {
    Notices.Kind.CLIP -> show("Share")
    Notices.Kind.FRIEND, Notices.Kind.INVITE -> show("Party & chat")
    else -> Unit
}

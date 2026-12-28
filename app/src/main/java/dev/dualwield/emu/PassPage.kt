package dev.dualwield.emu

import android.app.Activity
import java.util.Calendar
import kotlin.random.Random

/** Whether games of a system can be played together over the DualWield Network. The only place that decides it. */
fun playsTogether(s: Sys): Boolean = when (s) {
    Sys.NDS, Sys.GBA, Sys.N64 -> true
    // Not ready yet.
    Sys.SWITCH, Sys.SWITCH2, Sys.XBOX, Sys.PS2 -> false
    // These run in apps of their own.
    Sys.X360, Sys.PS4 -> false
}

/** What stays the same while the page is built again. Make one for each guide. */
class PassState {
    internal var open: Sys? = null
    internal var room = STEP
    internal companion object { const val STEP = 30 }
}

/**
 * DualWield Pass is only a view of the user's own library. [games] gives null while it is read. [now] is the game that is
 * running, if any. [play] opens a game.
 */
fun GuideBuilder.passPage(a: Activity, s: PassState, games: () -> List<Store.Game>?, now: Store.Game?, play: (Store.Game) -> Unit) {
    note("DualWield Pass is free. It shows the games in your library that you can play together with friends over the DualWield Network.")
    val all = games()
    if (all == null) { note("Reading your library"); return }
    val groups = all.filter { playsTogether(it.system) }.groupBy { it.system }.toSortedMap()
    if (groups.isEmpty()) {
        val names = Sys.entries.filter(::playsTogether).joinToString(", ") { it.label }
        note(if (names.isEmpty()) "No system can be played together yet." else "You have no such games yet. It works with games for: $names.")
        return
    }
    suggestion(a, groups.values.flatten().filter { it.file != now?.file })?.let { (g, why) ->
        heading("Play next")
        row(MenuItem(g.title, why, "play") { play(g) })
    }
    heading("Play together")
    for ((sys, list) in groups) {
        val open = s.open == sys
        row(MenuItem(sys.label, if (list.size == 1) "1 game" else "${list.size} games", sys.symbol()) {
            s.open = if (open) null else sys
            s.room = PassState.STEP
            rebuild()
        })
        if (!open) continue
        heading("${sys.label} games")
        for (g in list.take(s.room)) row(MenuItem(g.title, if (g.file == now?.file) "Playing now" else null, "play") { play(g) })
        if (list.size > s.room) row(MenuItem("Show more", "${list.size - s.room} left", "next") { s.room += PassState.STEP; rebuild() })
    }
}

/** A game that was never played, else the one that was not played for the longest time. The same one for the whole day. */
private fun suggestion(a: Activity, games: List<Store.Game>): Pair<Store.Game, String>? {
    if (games.isEmpty()) return null
    val recent = Store.recent(a)
    val fresh = games.filter { it.file.path !in recent && PlayTime.seconds(a, it) < 60 }
    val day = Calendar.getInstance().let { it.get(Calendar.YEAR) * 400 + it.get(Calendar.DAY_OF_YEAR) }
    if (fresh.isNotEmpty()) return fresh[Random(day).nextInt(fresh.size)] to "Not played yet"
    // Those that are not in the list of recent games were played longer ago than all others.
    return games.minByOrNull { recent[it.file.path] ?: 0L }!! to "Not played lately"
}

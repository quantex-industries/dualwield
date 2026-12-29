package dev.dualwield.emu

import android.app.Activity
import java.util.Calendar
import kotlin.random.Random

/** Whether games of a system can be played together over the DualWield Network. The only place that decides it. */
fun playsTogether(s: Sys): Boolean = s in GameHash.TOGETHER

/** What stays the same while the page is built again. Make one for each guide. */
class PassState {
    internal val room = HashMap<Sys, Int>()
    internal companion object { const val STEP = 15 }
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
        game(g, why) { play(g) }
    }
    // The covers themselves, not a list of consoles.
    for ((sys, list) in groups) {
        heading("${sys.label} \u00B7 " + if (list.size == 1) "1 game" else "${list.size} games")
        val room = s.room[sys] ?: PassState.STEP
        covers(list.take(room), { if (it.file == now?.file) "Playing now" else null }, play)
        if (list.size > room) row(MenuItem("More ${sys.label} games", "${list.size - room} left", "next") { s.room[sys] = room + PassState.STEP; rebuild() })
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

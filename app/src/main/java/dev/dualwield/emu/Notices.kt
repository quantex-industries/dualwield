package dev.dualwield.emu

import android.app.Activity
import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * What happened in DualWield itself, newest first. All processes write to the same small file, so every change is made under
 * a lock on a second file and then replaces the first one as a whole. Private to this app; nothing is sent anywhere.
 */
object Notices {
    enum class Kind(val icon: String) { UPDATE("download"), INSTALLED("check"), CLIP("camera"), FRIEND("friends"), INVITE("gamepad") }

    /** There is one of each [key]. [data] says what it is about: a version, the path of a clip, or an id. [seen] is the time, or 0. */
    class Notice(val key: String, val kind: Kind, val text: String, val data: String, val time: Long, val seen: Long)

    private const val MOST = 50
    private const val NAME = "notices.json"
    private fun dir(c: Context) = File(c.filesDir, "notices").apply { mkdirs() }

    fun update(c: Context, version: String) = add(c, Kind.UPDATE, version, "DualWield $version is available", version)
    /** Also takes away the news that it was available. */
    fun installed(c: Context, version: String) {
        change(c) { l -> l.filter { it.kind != Kind.UPDATE } }
        add(c, Kind.INSTALLED, version, "DualWield $version was installed", version)
    }
    fun clip(c: Context, title: String, path: String) = add(c, Kind.CLIP, path, "Clip saved: $title", path)
    fun friend(c: Context, id: String, name: String) = add(c, Kind.FRIEND, id, "$name wants to be your friend", id)
    /** [game] is null for an invite to a party. */
    fun invite(c: Context, id: String, name: String, game: String?) = add(c, Kind.INVITE, id, if (game == null) "$name invites you to a party" else "$name wants to play $game", id)

    /** Nothing happens if the same thing is already in the list, so it does not count as new again. */
    private fun add(c: Context, kind: Kind, id: String, text: String, data: String) {
        val key = "$kind $id"
        change(c) { l ->
            if (l.any { it.key == key }) l
            // Names come from other people.
            else listOf(Notice(key, kind, text.filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }.take(140), data, System.currentTimeMillis(), 0)) + l
        }
    }

    /** Everything from friends that waits for an answer now. What was answered or has ended goes away. */
    fun waiting(c: Context, requests: List<Pair<String, String>>, invites: List<Triple<String, String, String?>>) {
        val keys = requests.map { "${Kind.FRIEND} ${it.first}" } + invites.map { "${Kind.INVITE} ${it.first}" }
        change(c) { l -> l.filter { (it.kind != Kind.FRIEND && it.kind != Kind.INVITE) || it.key in keys } }
        for ((id, name) in requests) friend(c, id, name)
        for ((id, name, game) in invites) invite(c, id, name, game)
    }

    /** For something that was answered elsewhere or has ended, for example a friend request. */
    fun remove(c: Context, kind: Kind, id: String) = change(c) { l -> l.filter { it.key != "$kind $id" } }
    fun clear(c: Context) = change(c) { emptyList() }
    fun markSeen(c: Context) = change(c) { l ->
        if (l.none { it.seen == 0L }) l
        else l.map { if (it.seen != 0L) it else Notice(it.key, it.kind, it.text, it.data, it.time, System.currentTimeMillis()) }
    }

    /** An update that is already installed is no news, however it came here. */
    fun all(c: Context): List<Notice> {
        val now by lazy { Update.version(c) }
        return read(c).filter { it.kind != Kind.UPDATE || Update.isNewer(it.data, now) }
    }

    /** For the badge on the button. */
    fun unread(c: Context) = all(c).count { it.seen == 0L }

    /** Calls [changed] on the main thread after a change in any process. Keep the result, and call stopWatching() at the end. */
    fun watch(c: Context, changed: () -> Unit): FileObserver {
        val ui = Handler(Looper.getMainLooper())
        return object : FileObserver(dir(c), MOVED_TO) {
            override fun onEvent(event: Int, path: String?) { if (path == NAME) ui.post(changed) }
        }.apply { startWatching() }
    }

    private fun read(c: Context): List<Notice> = runCatching {
        val a = JSONArray(File(dir(c), NAME).readText())
        (0 until a.length()).mapNotNull { i ->
            // A newer version of the app may have written a kind that this one does not know.
            runCatching { a.getJSONObject(i).let { Notice(it.getString("key"), Kind.valueOf(it.getString("kind")), it.getString("text"), it.getString("data"), it.getLong("time"), it.getLong("seen")) } }.getOrNull()
        }
    }.getOrDefault(emptyList())

    /** The lock on the file keeps out other processes, [Synchronized] the other threads of this one. */
    @Synchronized
    private fun change(c: Context, by: (List<Notice>) -> List<Notice>) {
        runCatching {
            RandomAccessFile(File(dir(c), "lock"), "rw").use { f ->
                f.channel.lock().use {
                    val old = read(c)
                    val new = by(old).take(MOST)
                    if (new == old) return
                    val a = JSONArray()
                    for (n in new) a.put(JSONObject().put("key", n.key).put("kind", n.kind.name).put("text", n.text).put("data", n.data).put("time", n.time).put("seen", n.seen))
                    val tmp = File(dir(c), "$NAME.tmp")
                    tmp.writeText(a.toString())
                    check(tmp.renameTo(File(dir(c), NAME)))
                }
            }
        }.onFailure { android.util.Log.w("DualWield", "Notices could not be written", it) }
    }
}

/** [open] is called for a tap on an entry; what it does depends on its kind. */
fun GuideBuilder.notificationsPage(a: Activity, open: (Notices.Notice) -> Unit) {
    val all = Notices.all(a)
    if (all.isEmpty()) { note("Nothing new. Updates, clips, friend requests and invites appear here."); return }
    val now = System.currentTimeMillis()
    for (n in all) {
        // What was new when the page opened still says so while the page is built again.
        val new = n.seen == 0L || now - n.seen in 0 until 20_000
        val age = if (now - n.time < 60_000) "Just now" else DateUtils.getRelativeTimeSpanString(n.time, now, DateUtils.MINUTE_IN_MILLIS).toString()
        row(MenuItem(n.text, if (new) "New · $age" else age, n.kind.icon) { open(n) })
    }
    row(MenuItem("Clear all", null, "bin") { Notices.clear(a); rebuild() })
    Notices.markSeen(a)
}

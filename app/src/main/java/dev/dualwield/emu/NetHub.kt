package dev.dualwield.emu

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * All that the screens need from DualWield Network. The JSON is the one of `INet` in the shared plan. Every function is
 * called on one background thread, so it may block: [state] should wait for a moment until the service is bound, and throw
 * if that fails. [listen] may call back from any thread.
 */
interface NetLink {
    fun state(): String
    fun command(json: String)
    /** The last 50 messages before this time, as [{id (its time in ms), from, name, text, status}]. [with]: a friend's id or "party". */
    fun chat(with: String, before: Long): String
    fun listen(event: (String) -> Unit)
    fun close()
}

object NetLinks {
    private fun real(c: Context): NetLink? = NetReal(c)

    /** [testLink] is null in release builds, and in debug builds unless test data was asked for. */
    fun open(c: Context): NetLink? = testLink(c) ?: real(c.applicationContext)
}

class NetPerson(val id: String, val name: String, val online: Boolean = false, val game: String? = null, val system: String? = null, val relayed: Boolean = false, val pic: String? = null)
class NetMember(val id: String, val name: String, val ready: Boolean, val ping: Int?)
/** [system] is null for an invite to a party without a game. */
class NetInvite(val id: String, val from: String, val system: Sys?, val title: String, val sha: String)
class NetParty(val id: String, val host: String, val members: List<NetMember>, val game: String?, val system: Sys?, val ticket: String?)
class NetMessage(val from: String, val name: String?, val text: String, val time: Long, val status: String)

/** One reading of the service. Everything here came from other devices, so it is checked and cut before it is shown. */
class NetState private constructor(o: JSONObject) {
    val on = o.optBoolean("on")
    val relayOnly = o.optBoolean("relayOnly")
    /** "off", "starting", "online", "no_connection" or "error". */
    val status = o.optString("status")
    val joining = o.optBoolean("joining")
    /** People who were asked and have not answered, with the gamertag they were found by or their code. */
    val pending = list(o, "pending", 100) { f, id -> NetCode.friend(f.optString("code"))?.let { NetPerson(id, if (f.text("name") == null) NetCode.short(it) else NetText.name(f.optString("name"))) } }
    /** Of [pending]: "there" (it arrived), "waiting" (on the name server) or "" (on its way). */
    val sent = o.optJSONArray("pending")?.let { l -> (0 until l.length()).mapNotNull { l.optJSONObject(it) }.associate { it.optString("id") to it.optString("at") } }.orEmpty()
    /** Made up by a debug build. The screens say so. */
    val test = o.optBoolean("test")
    val me = o.optJSONObject("me").let { m -> NetPerson(NetText.id(m?.optString("id")).orEmpty(), NetText.name(m?.optString("name"))) }
    /** Our gamertag, or null. [tagState]: "checking", "ok" or "taken". */
    val tag = NetTag.clean(o.optJSONObject("me")?.text("tag"))
    val tagState = o.optJSONObject("me")?.optString("tagState").orEmpty()
    val code = NetCode.friend(o.optJSONObject("me")?.optString("code"))
    val friends = list(o, "friends", 500) { f, id -> NetPerson(id, NetText.name(f.optString("name")), f.optBoolean("online"),
        NetText.text(f.text("game"), 80).ifEmpty { null }, Sys.byId(f.text("system"))?.label, f.optString("path") == "relay", NetText.id(f.text("pic"))) }
    val requests = list(o, "requests", 50) { f, id -> NetPerson(id, NetText.name(f.optString("name"))) }
    val invites = list(o, "invites", 50) { f, id ->
        val system = Sys.byId(f.text("system")); val sha = f.optString("sha").lowercase()
        // Without a game it is an invite to the party. A game that can not be checked is dropped.
        if ((f.text("system") == null && f.optString("kind") != "game") || (system != null && SHA.matches(sha))) NetInvite(id, NetText.id(f.optString("from")).orEmpty(), system, NetText.text(f.text("title"), 80), sha) else null
    }
    val party = o.optJSONObject("party")?.let { p ->
        val g = p.optJSONObject("game")
        NetParty(NetText.id(p.optString("id")).orEmpty(), NetText.id(p.optString("host")).orEmpty(),
            list(p, "members", 16) { m, id -> NetMember(id, NetText.name(m.optString("name")), m.optBoolean("ready"), m.optInt("ping", -1).takeIf { it in 0..9999 }) },
            NetText.text(g?.text("title"), 80).ifEmpty { null }, Sys.byId(g?.text("system")), NetCode.party(p.text("ticket")))
    }

    fun nameOf(id: String) = if (id == me.id) me.name else friends.firstOrNull { it.id == id }?.name ?: party?.members?.firstOrNull { it.id == id }?.name ?: "Someone"

    companion object {
        private val SHA = Regex("[0-9a-f]{64}")
        fun of(json: String): NetState? = runCatching { NetState(JSONObject(json)) }.getOrNull()

        private fun JSONObject.text(k: String) = if (isNull(k)) null else optString(k).ifEmpty { null }

        private fun <T : Any> list(o: JSONObject, key: String, max: Int, make: (JSONObject, String) -> T?): List<T> {
            val a = o.optJSONArray(key) ?: return emptyList()
            return (0 until minOf(a.length(), max)).mapNotNull { i -> a.optJSONObject(i)?.let { f -> NetText.id(f.optString("id"))?.let { make(f, it) } } }
        }

        fun messages(json: String): List<NetMessage> = runCatching {
            val a = JSONArray(json)
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.takeLast(50).mapNotNull { m ->
                val text = NetText.text(m.optString("text"), 500)
                if (text.isEmpty()) null else NetMessage(NetText.id(m.optString("from")).orEmpty(), m.text("name")?.let(NetText::name), text, m.optLong("id"), m.optString("status"))
            }
        }.getOrDefault(emptyList())
    }
}

/** Checks for single values from outside. */
internal object NetText {
    private val ID = Regex("[A-Za-z0-9_\\-]{1,128}")
    fun id(s: String?) = s?.takeIf { it.length <= 128 && ID.matches(it) }
    fun name(s: String?) = text(s, 24).ifEmpty { "Player" }

    /** Plain text on one line, without characters that hide or turn around what follows. */
    fun text(s: String?, max: Int): String {
        if (s == null) return ""
        val out = StringBuilder()
        for (c in s.take(max)) out.append(when {
            c.isWhitespace() || Character.isISOControl(c) -> ' '
            Character.getType(c) == Character.FORMAT.toInt() && c != '\u200D' -> continue
            else -> c
        })
        if (out.isNotEmpty() && out.last().isHighSurrogate()) out.setLength(out.length - 1)
        return out.toString().trim()
    }
}

/** The rules for gamertags, the same as in the network core. */
internal object NetTag {
    const val MAX = 15
    private val TAG = Regex("[A-Za-z][A-Za-z0-9 _\\-]{2,14}")
    fun clean(s: String?): String? = s?.take(100)?.trim()?.removePrefix("@")?.replace(Regex("\\s+"), " ")?.trim()
        ?.takeIf { t -> TAG.matches(t) && t.filter(Char::isLetterOrDigit).let { it.length >= 3 && it.lowercase() !in listOf("player", "dualwield") } }
}

/** The answer to a search. [code] is null if nobody has this gamertag. */
class NetFound(val tag: String, val code: String?, val me: Boolean, val friend: Boolean)

/** Friend codes and party tickets, from the keyboard or from a link. Nothing else gets through. */
object NetCode {
    private const val MAX = 2048
    private val KEY = Regex("[A-Z2-7]{52}")
    private val TICKET = Regex("[A-Za-z0-9_\\-]{8,1500}")

    /** The code as `DW-...`, or null. Spaces, line ends and small letters are fine, and so is the whole link. */
    fun friend(s: String?): String? {
        if (s == null || s.length > MAX) return null
        val t = s.filterNot { it.isWhitespace() }.uppercase(java.util.Locale.ROOT).removePrefix("DUALWIELD://FRIEND/")
        if (!t.startsWith("DW-")) return null
        return t.drop(3).replace("-", "").takeIf(KEY::matches)?.let { "DW-$it" }
    }

    fun party(s: String?): String? = s?.takeIf { it.length <= MAX }?.trim()?.removePrefix("dualwield://party/")?.takeIf(TICKET::matches)

    fun friendLink(code: String) = "dualwield://friend/$code"
    fun partyLink(ticket: String) = "dualwield://party/$ticket"

    /** Short enough to compare by eye. */
    fun short(code: String) = code.take(7) + "\u2026" + code.takeLast(4)
    /** In groups of four, to read it aloud. */
    fun spaced(code: String) = "DW " + code.drop(3).chunked(4).joinToString(" ")

    class Link(val friend: String?, val party: String?)

    /** Null if this is not one of our links. Both parts are null if it is one but damaged. */
    fun link(u: Uri?): Link? {
        if (u == null || !u.isHierarchical || u.scheme != "dualwield") return null
        val part = u.pathSegments.singleOrNull()?.takeIf { u.toString().length <= MAX && u.query == null && u.fragment == null }
        return when (u.host) { "friend" -> Link(friend(part), null); "party" -> Link(null, party(part)); else -> Link(null, null) }
    }
}

interface NetWatcher {
    fun changed()
    fun invited(i: NetInvite) {}
    fun requested(p: NetPerson) {}
    fun failed(text: String) {}
    fun found(f: NetFound) {}
}

/** The one place in each process that talks to the network service. Main thread only, except for the work on [line]. */
object NetHub {
    private val main = Handler(Looper.getMainLooper())
    private val line = Executors.newSingleThreadExecutor()
    private val watchers = ArrayList<NetWatcher>()
    private var link: NetLink? = null
    private var users = 0
    private var app: Context? = null
    @Volatile private var last: String? = null
    private var asked = false
    private var seen: MutableSet<String>? = null
    private val hidden = HashSet<String>()
    private val chats = HashMap<String, List<NetMessage>>()
    private val unread = HashMap<String, Int>()

    /** False: this build has no network. */
    val present get() = link != null
    var state: NetState? = null
        private set
    /** The chat on the screen, which has nothing unread. */
    var reading: String? = null
        set(v) { field = v; if (v != null) unread.remove(v) }

    /** Our own picture for "me", the one of a friend, or null. */
    fun face(c: Context, id: String): android.graphics.Bitmap? = if (id == "me" || id == state?.me?.id) Pfp.mine(c)
        else state?.friends?.firstOrNull { it.id == id }?.pic?.let { Pfp.of(c, id, it) }

    val requests get() = state?.takeIf { it.on }?.requests?.size ?: 0
    val invites get() = state?.takeIf { it.on }?.invites.orEmpty().filter { it.id !in hidden }
    fun unread(with: String) = unread[with] ?: 0
    private fun waiting() = invites.size + (state?.takeIf { it.on }?.requests?.size ?: 0)
    /** Something new waits on the page Party & chat. */
    fun news() = waiting() > 0 || unread.isNotEmpty()

    /** Between onStart and onStop, so nothing keeps running after DualWield was left. */
    fun open(c: Context) {
        if (users++ > 0) return
        val l = NetLinks.open(c) ?: return
        app = c.applicationContext
        link = l
        run(l) { l.listen { e -> main.post { if (link === l) event(e) } } }
        refresh()
    }

    fun close() {
        if (users == 0 || --users > 0) return
        val l = link ?: return
        link = null; last = null; asked = false
        // An old reading must not answer questions after the next [open].
        state = null
        line.execute { runCatching { l.close() } }
    }

    fun watch(w: NetWatcher) { if (w !in watchers) watchers += w }
    fun unwatch(w: NetWatcher) { watchers -= w }
    private fun tell(f: (NetWatcher) -> Unit) = watchers.toList().forEach(f)

    private fun run(l: NetLink, work: () -> Unit) = line.execute {
        runCatching(work).onFailure { main.post { if (link === l) tell { it.failed("DualWield Network does not answer.") } } }
    }

    fun refresh() {
        val l = link ?: return
        if (asked) return
        asked = true
        run(l) {
            val text = try { l.state() } finally { main.post { asked = false } }
            if (text == last) return@run
            val s = NetState.of(text)
            main.post { if (link === l && s != null) { last = text; take(s) } }
        }
    }

    private fun take(s: NetState) {
        state = s
        app?.let { c -> if (s.on) line.execute {
            Notices.waiting(c, s.requests.map { it.id to it.name }, s.invites.map { i -> Triple(i.id, s.friends.firstOrNull { it.id == i.from }?.name ?: "A friend", i.title.ifEmpty { null }) })
        } }
        tell { it.changed() }
        val ids = s.invites.map { "i" + it.id } + s.requests.map { "r" + it.id }
        val old = seen
        seen = ids.toMutableSet()
        // What was waiting already when DualWield was opened is in the guide.
        if (old == null || !s.on) return
        s.requests.filter { "r" + it.id !in old }.forEach { p -> tell { it.requested(p) } }
        s.invites.filter { "i" + it.id !in old && it.id !in hidden }.forEach { i -> tell { it.invited(i) } }
    }

    private fun event(json: String) {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return
        when (o.optString("type")) {
            "chat" -> {
                val with = NetText.id(o.optString("with")) ?: NetText.id(o.optString("from")) ?: return
                // The other events are about messages of our own that arrived or did not.
                if (with != reading && o.optJSONObject("message")?.optString("status") == "received") unread[with] = unread(with) + 1
                load(with)
            }
            "found", "not_found" -> {
                val tag = NetTag.clean(o.optString("tag")) ?: return
                val code = if (o.optString("type") == "found") NetCode.friend(o.optString("code")) ?: return else null
                tell { it.found(NetFound(tag, code, o.optBoolean("me"), o.optBoolean("friend"))) }
            }
            "error" -> { val t = NetText.text(o.optString("text").ifEmpty { o.optString("message") }, 200); if (t.isNotEmpty()) tell { it.failed(t) }; refresh() }
            else -> refresh()
        }
    }

    fun command(what: String, vararg more: Pair<String, Any?>) {
        val l = link ?: return
        val o = JSONObject().put("do", what)
        for ((k, v) in more) o.put(k, v)
        run(l) { l.command(o.toString()) }
        // A reading that is already on its way may be from before the command.
        asked = false
        refresh()
    }

    fun hide(i: NetInvite) { hidden += i.id; command("decline", "id" to i.id); tell { it.changed() } }

    fun chat(with: String) = chats[with]

    /** [older]: the messages before the ones that are there. */
    fun load(with: String, older: Boolean = false) {
        val l = link ?: return
        val before = if (older) chats[with]?.firstOrNull()?.time ?: return else Long.MAX_VALUE
        run(l) {
            val found = NetState.messages(l.chat(with, before))
            main.post {
                val now = chats[with].orEmpty()
                chats[with] = when {
                    older -> found + now
                    // Keep what was loaded before the newest page.
                    found.isNotEmpty() -> now.takeWhile { it.time < found.first().time } + found
                    else -> found
                }
                tell { it.changed() }
            }
        }
    }

    fun say(with: String, text: String) { command("chat", "with" to with, "text" to text.take(500)); load(with) }
}

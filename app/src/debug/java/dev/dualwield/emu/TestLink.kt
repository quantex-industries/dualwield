package dev.dualwield.emu

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

/**
 * TEST DATA, only in debug builds: friends that do not exist, to look at the screens without a network. Turn it on or off with
 * adb shell am start -n dev.dualwield.emu/.MainActivity --ez fake_net true
 */
internal fun testLink(c: Context): NetLink? {
    val p = c.applicationContext.getSharedPreferences("test_net", Context.MODE_PRIVATE)
    (c as? Activity)?.intent?.takeIf { it.hasExtra("fake_net") }?.let { p.edit().putBoolean("on", it.getBooleanExtra("fake_net", false)).commit() }
    return if (p.getBoolean("on", false)) TestNet(p.getBoolean("started", false)) { p.edit().putBoolean("started", it).commit() } else null
}

private class TestNet(private var on: Boolean, private val keep: (Boolean) -> Unit) : NetLink {
    private val clock = Handler(Looper.getMainLooper())
    private var tell: (String) -> Unit = {}
    private var name = "Player"
    private var relay = false
    private var ready = false
    private val friends = arrayListOf("t1" to "Test Mia", "t2" to "Test Leo with a long name", "t3" to "Test Zoe", "t4" to "Test Ben")
    private val requests = arrayListOf("t5" to "Test Ana")
    private val invites = ArrayList<JSONObject>()
    private var party: ArrayList<Pair<String, String>>? = null
    private var game: JSONObject? = null
    private val chats = HashMap<String, ArrayList<JSONObject>>()

    init {
        for (i in 1..70) say("t1", if (i % 3 == 0) "me" else "t1", if (i % 7 == 0) "Test message $i, a longer one that needs more than one line to be read in the narrow column of the guide." else "Test message $i", i != 69)
        clock.postDelayed({ if (on) invite("t1") }, 8000)
    }

    private var time = System.currentTimeMillis() - 100_000
    @Synchronized private fun say(with: String, from: String, text: String, delivered: Boolean = true) {
        time += 1000
        chats.getOrPut(with) { ArrayList() } += JSONObject().put("from", from).put("name", (friends + ("me" to name)).toMap()[from]).put("text", text).put("id", time).put("status", if (from != "me") "received" else if (delivered) "delivered" else "not_delivered")
    }

    private fun invite(from: String) {
        invites += JSONObject().put("id", "inv${time++}").put("from", from).put("system", "gba").put("title", "Test Game").put("sha", "0".repeat(64))
        tell("""{"type":"invite"}""")
    }

    private fun people(l: List<Pair<String, String>>, more: JSONObject.(String) -> Unit = {}) = JSONArray(l.map { (id, n) -> JSONObject().put("id", id).put("name", n).apply { more(id) } })

    @Synchronized override fun state(): String = JSONObject().put("test", true).put("on", on).put("status", if (on) "online" else "off").put("relayOnly", relay)
        .put("me", JSONObject().put("id", "me").put("name", name).put("tag", name).put("tagState", "ok").put("code", "DW-" + "TEST".repeat(13)))
        .put("friends", people(friends) { id ->
            put("online", id == "t1" || id == "t2").put("path", if (id == "t2") "relay" else "direct")
            if (id == "t1") put("game", "Test Game").put("system", "gba")
        })
        .put("requests", people(requests)).put("invites", JSONArray(invites))
        .put("party", party?.let { p -> JSONObject().put("id", "party1").put("host", "me").put("ticket", "testticket1234").put("game", game)
            .put("members", people(p) { id -> put("ready", id != "me" || ready); if (id != "me") put("ping", 34) }) } ?: JSONObject.NULL).toString()

    @Synchronized override fun command(json: String) {
        val o = JSONObject(json)
        val id = o.optString("id")
        when (o.getString("do")) {
            "on" -> { on = true; keep(true) }
            "off" -> { on = false; party = null; keep(false) }
            "name" -> name = o.getString("name")
            "tag" -> name = o.getString("tag")
            "find" -> { val t = o.getString("tag"); clock.postDelayed({ tell(JSONObject().put("type", if (t.startsWith("No", true)) "not_found" else "found").put("tag", t).put("code", "DW-" + "FRND".repeat(13)).toString()) }, 800) }
            "relayOnly" -> relay = o.getBoolean("value")
            "accept" -> requests.firstOrNull { it.first == id }?.let { requests -= it; friends += it }
            "decline" -> { requests.removeAll { it.first == id }; invites.removeAll { it.getString("id") == id } }
            "remove", "block" -> { friends.removeAll { it.first == id }; requests.removeAll { it.first == id } }
            "party_create", "party_accept" -> party = arrayListOf("me" to name)
            "party_invite" -> friends.firstOrNull { it.first == id }?.let { f -> val p = party ?: arrayListOf("me" to name).also { party = it }; if (f !in p) p += f }
            "party_leave" -> { party = null; ready = false; game = null }
            "ready" -> ready = o.getBoolean("value")
            "game_invite" -> { if (party == null) party = arrayListOf("me" to name); game = o }
            "game_accept" -> invites.removeAll { it.getString("id") == id }
            "chat" -> {
                val with = o.getString("with")
                val there = with == "party" || with == "t1" || with == "t2"
                say(with, "me", o.getString("text"), there)
                if (there) clock.postDelayed({ say(with, if (with == "party") "t1" else with, "Test answer"); tell("""{"type":"chat","with":"$with","message":{"status":"received"}}""") }, 1500)
            }
            "add" -> clock.post { tell("""{"type":"error","text":"This is test data. No request was sent."}""") }
        }
        tell("""{"type":"state"}""")
    }

    @Synchronized override fun chat(with: String, before: Long) = JSONArray(chats[with].orEmpty().filter { it.getLong("id") < before }.takeLast(50)).toString()
    override fun listen(event: (String) -> Unit) { tell = event }
    override fun close() { clock.removeCallbacksAndMessages(null) }
}

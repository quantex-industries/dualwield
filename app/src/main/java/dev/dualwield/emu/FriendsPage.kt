package dev.dualwield.emu

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min

private const val INTRO = "Friends, chat and playing together go directly from device to device. There is no password and no e-mail address.\n\n" +
    "Your gamertag is public, so people can find you: it is kept with your friend code on a public name server of the iroh project. Only your friends get your picture.\n\n" +
    "Public servers of the iroh project help devices find each other, and pass the encrypted data on if they can't connect directly. They see IP addresses, but never what you write or play.\n\n" +
    "Your friends see when you are online and what you play. They can also see your IP address, unless \u201cUse relays only\u201d is on. That is slower.\n\n" +
    "A friend request for somebody who is away waits on the name server. It is encrypted, so only they can read it.\n\nMessages only arrive while you are both online."
private const val NAMES = "A gamertag has 3 to 15 letters, numbers, spaces, - or _ and begins with a letter."
private const val JOIN = "net_join"
private const val MISSING = "DualWield Network is not part of this version yet."

/** What the screens of the network need from the library or the game around them. */
interface NetHost {
    val activity: Activity
    val guide: PauseGuide?
    /** The game being played, or the one chosen in the library. */
    val game: Store.Game?
    /** In a game, not in the library. */
    val playing: Boolean
    /** Where the banner goes. */
    val root: FrameLayout?
    /** Opens the guide on the page Party & chat, or turns to it. */
    fun openParty()
    fun closeGuide()
    /** Only in a game: a question is on the screen, so the game waits. */
    fun hold(on: Boolean) {}
    /** Only in the library: starts [g] with [session] in the extra `net_session`, see [LaunchActivity.start]. */
    fun launch(g: Store.Game, session: String) {}
    /** Only in a game: the invite for it is on its way, so this device is the host now. */
    fun hosting() {}
    /** This game is already one with friends. */
    val together get() = false
}

/** The page Party & chat. [invite] is the text for other apps, or null without a game. */
fun GuideBuilder.partyPage(a: Activity, net: NetUi, invite: String?) {
    net.party(this)
    heading("Other apps")
    friendRows(a, invite)
}

/** Name, code and network. The settings of the app can follow below. */
@Suppress("UNUSED_PARAMETER")
fun GuideBuilder.accountPage(a: Activity, net: NetUi) = net.account(this)

/** Everything of the network that one activity shows. It is active between [start] and [stop]. */
class NetUi(private val host: NetHost) : NetWatcher {
    private val a get() = host.activity
    private var banner: NetBanner? = null
    private var stopped = true
    private var hashing = false
    private var told = false

    /** In onStart. */
    fun start() { stopped = false; told = false; NetHub.watch(this); NetHub.open(a); answer() }

    /** In onStop. */
    fun stop() {
        if (told && host.playing) NetHub.command("playing", "system" to "", "game" to "")
        stopped = true; NetHub.unwatch(this); NetHub.close(); dropBanner()
    }

    /** Friends see the game that is really running, and nothing while only the library is open. */
    private fun tell() {
        val on = NetHub.state?.on == true
        if (on && !told) {
            val g = if (host.playing) host.game else null
            NetHub.command("playing", "system" to (g?.system?.id ?: ""), "game" to NetText.text(g?.title, 80))
        }
        told = on
    }

    // ------------------------------------------------------------ news

    override fun changed() {
        tell()
        answer()
        // Android shows the notification of a party only with permission. Asked once, when there is a party.
        if (NetHub.state?.party != null && !stopped && !host.playing && android.os.Build.VERSION.SDK_INT >= 33 && !Store.prefs(a).getBoolean("asked_notify", false)) {
            Store.prefs(a).edit().putBoolean("asked_notify", true).apply()
            a.requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 77)
        }
        host.guide?.refresh()
        banner?.let { if (!it.valid()) dropBanner() }
    }

    override fun failed(text: String) { looking = null; toast(text) }

    /** The gamertag that was typed here. The other windows of DualWield hear the answer as well. */
    private var looking: String? = null

    override fun found(f: NetFound) {
        fun plain(s: String?) = s?.filter(Char::isLetterOrDigit)?.lowercase()
        if (stopped || looking == null || plain(looking) != plain(f.tag)) return
        looking = null
        when {
            f.code == null -> a.glassMessage("Nobody has this gamertag", "\u201C${f.tag}\u201D was not found. Check the spelling. Your friend must have chosen a gamertag, and the network must have been on lately.", "Try again", "Close") { findFriend(f.tag) }
            f.me -> toast("That is you")
            f.friend -> toast("You are already friends. If they removed you, remove them from your list and ask again.")
            else -> a.glassMessage("Add ${f.tag}?", "They get a request with your name. If they accept, you see each other's games, pictures and online state, and each other's IP address unless you use relays only.\n\n" +
                "Code ${NetCode.short(f.code)}", "Send request", "Cancel") {
                NetHub.command("add", "code" to f.code, "tag" to f.tag)
                toast("Sending the request to ${f.tag}")
            }
        }
    }

    /** By gamertag. A code or a link in the same field works too. */
    private fun findFriend(old: String = "") {
        a.glassInput("Add a friend", "Type their gamertag", old, 300, "Find", paste = true) { t ->
            val code = NetCode.friend(t); val tag = NetTag.clean(t)
            when {
                code != null -> ask(code)
                tag == null -> a.glassMessage("That is not a gamertag", NAMES, "Try again", "Cancel") { findFriend(t.take(40)) }
                else -> { looking = tag; NetHub.command("find", "tag" to tag); toast("Looking for $tag\u2026") }
            }
        }
    }

    override fun invited(i: NetInvite) {
        val from = NetHub.state?.nameOf(i.from) ?: return
        show(NetBanner(a, if (i.system == null) "party" else "gamepad", if (i.system == null) "$from invites you to a party" else "$from wants to play",
            if (i.system == null) "Chat and play together" else "${i.title} \u00B7 ${i.system.label}", if (host.playing) null else "Y",
            { NetHub.invites.any { it.id == i.id } }, listOf("Join" to { join(i) }, "Later" to {}), ::dropBanner))
    }

    override fun requested(p: NetPerson) = show(NetBanner(a, "add", "${p.name} wants to be your friend", "Answer in the menu", if (host.playing) null else "Y",
        { NetHub.state?.requests.orEmpty().any { it.id == p.id } }, listOf("Open" to { host.openParty() }, "Later" to {}), ::dropBanner))

    private fun show(b: NetBanner) {
        // The guide shows it anyway.
        if (stopped || host.guide != null) return
        val root = host.root ?: return
        dropBanner()
        banner = b
        root.addView(b, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        Feedback.give(Feedback.Kind.OPEN)
    }

    fun dropBanner() { banner?.let { (it.parent as? FrameLayout)?.removeView(it) }; banner = null }

    /** Y answers the banner in the library. In a game that button belongs to the game, so the guide answers there. */
    fun key(e: KeyEvent): Boolean {
        val b = banner
        if (b == null || host.playing || e.keyCode != KeyEvent.KEYCODE_BUTTON_Y) return false
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) b.first()
        return true
    }

    // ------------------------------------------------------------ pages

    /** False if there is nothing to show but the way to turn it on. */
    private fun ready(b: GuideBuilder): NetState? {
        if (!NetHub.present) { b.note(MISSING); return null }
        val s = NetHub.state
        if (s == null) { b.note("Starting DualWield Network\u2026"); return null }
        if (s.test) b.note("TEST DATA. These people do not exist.")
        if (s.on) {
            when (s.status) {
                "starting" -> b.note("Connecting\u2026")
                "no_connection" -> b.note("There is no internet connection.")
                "error" -> b.note("The network could not start. Turn it off and on again.")
            }
            if (s.joining) b.note("Joining the party\u2026")
            return s
        }
        b.note("Add friends, chat and play together. It is off until you turn it on.")
        b.row(MenuItem("Turn on DualWield Network", null, "friends") { b.open(intro(b)) })
        return null
    }

    fun party(b: GuideBuilder) {
        val s = ready(b) ?: return
        invites(b, s)
        requests(b, s)
        members(b, s)
        people(b, s)
    }

    private fun requests(b: GuideBuilder, s: NetState) {
        if (s.requests.isNotEmpty()) b.heading("Friend requests")
        for (p in s.requests) {
            b.person(p.id, p.name, "Wants to be your friend", null) { b.open(requestSheet(b, p)) }
            b.buttons(p.id, MenuItem("Accept", null, "check") { NetHub.command("accept", "id" to p.id) }, MenuItem("Decline", null, "close") { NetHub.command("decline", "id" to p.id) })
        }
    }

    private fun people(b: GuideBuilder, s: NetState, add: Boolean = true) {
        val (on, off) = s.friends.sortedBy { it.name.lowercase() }.partition { it.online }
        b.heading(if (on.isEmpty()) "Friends" else "Friends \u00B7 ${on.size} online")
        for (p in on + off) friend(b, p)
        if (s.friends.isEmpty() && s.pending.isEmpty()) b.note("No friends here yet. Add one by gamertag.")
        for (p in s.pending) b.person(p.id, p.name, when (s.sent[p.id]) { "there" -> "Request arrived. Waiting for a yes"; "waiting" -> "They get it when they open DualWield"; else -> "Sending the request\u2026" }, null) {
            b.open(ask("Take back the request?", "${p.name} has not answered. They get the request when DualWield is open on their device and their network is on.", "Take back", b) { NetHub.command("remove", "id" to p.id); b.back() })
        }
        if (add) b.row(MenuItem("Add a friend", "By gamertag", "add") { findFriend() })
    }

    /** What the Account tab opens: requests in both directions and everybody on the list. */
    private fun friendsPage(b: GuideBuilder) = b.page("Friends") {
        val s = ready(this) ?: return@page
        row(MenuItem("Send a friend request", "By gamertag", "add") { findFriend() })
        requests(this, s)
        people(this, s, add = false)
        row(MenuItem("Use a code or QR code", null, "share") { open(addSheet(this)) })
    }

    fun account(b: GuideBuilder) {
        val s = NetHub.state
        if (s == null || !s.on) { ready(b); if (s == null) return }
        else {
            ready(b)
            b.person("me", s.me.name, tagText(s), null) { b.open(mySheet()) }
            val n = s.requests.size; val here = s.friends.count { it.online }
            b.row(MenuItem("Friends", if (n == 1) "1 request" else if (n > 1) "$n requests" else if (here > 0) "$here online" else "${s.friends.size}", "friends") { friendsPage(b) })
        }
        b.row(MenuItem("Gamertag", s.tag ?: "Choose", "remap") { askName {} })
        b.row(MenuItem("Profile picture", if (Pfp.mine(a) == null) "Choose" else "Change", "camera") { if (Pfp.mine(a) == null) pickPicture() else b.open(pictureSheet(b)) })
        if (s.on) b.row(MenuItem("Your code", "Show", "share") { b.open(mySheet()) })
        relays(s) { b.row(it) }
        if (s.on) b.row(MenuItem("DualWield Network", "On", "quit") { NetHub.command("off") })
        b.note("Relays hide your IP address from friends, but are slower.")
    }

    private fun tagText(s: NetState) = when {
        s.tag == null -> "Choose a gamertag first"
        s.tagState == "taken" -> "Taken by someone else"
        s.tagState == "checking" -> "Checking your gamertag\u2026"
        else -> "Friends can find you"
    }

    private fun pickPicture() {
        runCatching { a.startActivity(Intent(a, PfpActivity::class.java), ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()) }.onFailure { toast("Pictures can't be chosen on this device") }
    }

    private fun pictureSheet(b: GuideBuilder) = GuideSheet({ "Profile picture" }) {
        text("Your friends see it. Everybody else only sees the first letter of your name.")
        Pfp.mine(a)?.let { p -> view(ImageView(a).apply { setImageDrawable(RoundPicture(p)); contentDescription = "Your profile picture" }, LinearLayout.LayoutParams(a.dp(128), a.dp(128)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = a.dp(8); bottomMargin = a.dp(16) }) }
        foot(MenuItem("Change", null, "camera") { b.back(); pickPicture() }, MenuItem("Remove", null, "bin") { Pfp.clear(a); NetHub.command("avatar"); b.back(); b.rebuild() })
    }

    private fun friend(b: GuideBuilder, p: NetPerson) = b.person(p.id, p.name, status(p), p.online, NetHub.unread(p.id)) { b.open(chatSheet(b, p.id)) }

    private fun status(p: NetPerson) = when {
        !p.online -> "Offline"
        p.game != null -> if (p.system != null) "${p.game} \u00B7 ${p.system}" else p.game
        else -> "Online"
    }

    private fun relays(s: NetState, row: (MenuItem) -> Unit) = row(MenuItem("Use relays only", if (s.relayOnly) "On" else "Off", "link") { NetHub.command("relayOnly", "value" to !s.relayOnly) })

    private fun invites(b: GuideBuilder, s: NetState) {
        val all = NetHub.invites
        if (all.isNotEmpty()) b.heading("Invites")
        for (i in all) {
            b.person(i.id, s.nameOf(i.from), if (i.system == null) "Invites you to a party" else "${i.title} \u00B7 ${i.system.label}", null, who = i.from) { join(i) }
            b.buttons(i.id, MenuItem("Join", null, "play") { join(i) }, MenuItem("Decline", null, "close") { NetHub.hide(i) })
        }
    }

    private fun members(b: GuideBuilder, s: NetState) {
        val p = s.party
        if (p == null) {
            b.heading("Party")
            b.row(MenuItem("Start a party", null, "party") { NetHub.command("party_create") })
            return
        }
        b.heading(if (p.members.size == 1) "Party \u00B7 only you" else "Party \u00B7 ${p.members.size} players")
        for (m in p.members) {
            val known = s.friends.any { it.id == m.id }
            b.person(m.id, if (m.id == s.me.id) "${m.name} (you)" else m.name, listOfNotNull(if (m.id == p.host) "Host" else null, if (m.ready) "Ready" else "Not ready",
                m.ping?.let { "$it ms" }).joinToString(" \u00B7 "), if (m.id == s.me.id) null else true) { if (known) b.open(chatSheet(b, m.id)) }
        }
        val hosting = p.host == s.me.id
        val mine = p.members.firstOrNull { it.id == s.me.id }?.ready == true
        b.row(MenuItem("I'm ready", if (mine) "Yes" else "No", "check") { NetHub.command("ready", "value" to !mine) })
        b.row(MenuItem("Party chat", NetHub.unread("party").takeIf { it > 0 }?.let { "$it new" }, "chat") { b.open(chatSheet(b, "party")) })
        if (p.game != null) b.note("Chosen: ${p.game}" + (p.system?.let { " \u00B7 ${it.label}" } ?: ""))
        if (hosting) play(null) { b.row(it) }?.let(b::note) else b.note("The host chooses the game.")
        if (hosting) b.row(MenuItem("Invite a friend", null, "add") { b.open(inviteSheet(b)) })
        if (p.ticket != null) b.row(MenuItem("Share party link", null, "share") { share("Join my DualWield party: ${NetCode.partyLink(p.ticket)}") })
        b.row(MenuItem("Leave party", null, "quit") { b.open(ask("Leave the party?", if (host.playing) "Playing together ends for you. Your game stays open." else "You can come back with a new invite.", "Leave", b) {
            NetHub.command("party_leave"); b.back()
        }) })
    }

    /** Adds the item to invite to the current game, or returns why there is none. */
    private fun play(to: String?, row: (MenuItem) -> Unit): String? {
        val g = host.game ?: return "Choose a game in the library to play it together."
        if (g.system !in GameHash.TOGETHER) return "Playing ${g.system.label} games together does not work yet."
        row(MenuItem("Invite to play", g.title, "gamepad") { invite(g, to) })
        return null
    }

    private fun invite(g: Store.Game, to: String?, sure: Boolean = false) {
        if (hashing) { toast("Still preparing the last invite"); return }
        if (to == null && (NetHub.state?.party?.members?.size ?: 0) < 2) { toast("Nobody else is in your party yet. Choose a friend to invite first."); return }
        if (host.playing && !host.together && !sure) {
            a.glassMessage("Start again together?", "${g.title} starts again for everybody. What you did not save in the game is lost.", "Start again", "Cancel") { invite(g, to, sure = true) }
            return
        }
        hashing = true
        if (g.file.length() > 256L shl 20) toast("Preparing the invite. A large game takes a while the first time.")
        val app = a.applicationContext
        thread {
            val sha = runCatching { GameHash.of(app, g.file) { a.isDestroyed } }.getOrNull()
            a.runOnUiThread {
                hashing = false
                if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                val s = NetHub.state
                if (sha == null) { toast("The game file could not be read"); return@runOnUiThread }
                if (s?.on != true) return@runOnUiThread
                // Starts a party if there is none.
                NetHub.command("game_invite", "to" to to, "system" to g.system.id, "title" to NetText.text(g.title, 80), "sha" to sha)
                if (host.together) Unit else if (host.playing) host.hosting() else { host.closeGuide(); host.launch(g, "host") }
            }
        }
    }

    // ------------------------------------------------------------ sheets

    private fun intro(b: GuideBuilder) = GuideSheet({ "DualWield Network" }, { "Before you turn it on" }) {
        val s = NetHub.state
        text(INTRO)
        row(MenuItem("Gamertag", s?.tag ?: "Choose", "friends") { askName {} })
        if (s != null) relays(s) { row(it) }
        foot(MenuItem("Turn on", null, "check") { NetHub.command("on"); b.back() }, MenuItem("Not now") { b.back() })
    }

    private fun askName(then: () -> Unit) {
        val s = NetHub.state
        a.glassInput("Your gamertag", "Friends find you by it. $NAMES", s?.tag ?: NetTag.clean(s?.me?.name) ?: "", NetTag.MAX, "Save") { t ->
            val tag = NetTag.clean(t)
            if (tag == null) a.glassMessage("Choose another gamertag", NAMES, "Try again", "Cancel") { askName(then) }
            else { NetHub.command("tag", "tag" to tag); then() }
        }
    }

    private fun mySheet() = GuideSheet({ "Your code" }, { NetHub.state?.me?.name }) {
        val code = NetHub.state?.code
        if (code == null) text("There is no code yet.") else code(this, code)
        row(MenuItem("Change your gamertag", NetHub.state?.tag, "remap") { askName {} })
        if (code != null) foot(MenuItem("Share", null, "share") { shareCode(code) }, MenuItem("Copy", null, "slot") { copy(code) })
    }

    private fun code(s: SheetBuilder, code: String) {
        val qr = Qr.of(NetCode.friendLink(code))
        if (qr != null) s.view(QrView(a, qr), LinearLayout.LayoutParams(a.dp(188), a.dp(188)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = a.dp(4); bottomMargin = a.dp(12) })
        s.view(a.label(NetCode.spaced(code), 14f, 600, lines = 6).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.3f); contentDescription = "Friend code $code" }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = a.dp(12) })
    }

    private fun addSheet(b: GuideBuilder) = GuideSheet({ "Add a friend" }) {
        val code = NetHub.state?.code
        text("Your friend scans this with the camera, or opens your link. They have to accept your request.")
        if (code != null) {
            code(this, code)
            foot(MenuItem("Share link", null, "share") { shareCode(code) }, MenuItem("Copy code", null, "slot") { copy(code) })
        }
        foot(MenuItem("Enter a friend's code", null, "remap") { enterCode { b.back() } })
    }

    private fun enterCode(old: String = "", then: () -> Unit) {
        a.glassInput("Friend code", "It starts with DW-", old, 300, "Add", code = true, paste = true) { t ->
            val code = NetCode.friend(t)
            if (code == null) a.glassMessage("That is not a friend code", "A code starts with DW- and has 52 letters and numbers after that. Check it and try again.", "Try again", "Cancel") { enterCode(t, then) }
            else { ask(code); then() }
        }
    }

    private fun ask(code: String) {
        if (code == NetHub.state?.code) { toast("That is your own code"); return }
        NetHub.command("add", "code" to code)
        toast("Sending the request. Your friend has to accept it.")
    }

    private fun requestSheet(b: GuideBuilder, p: NetPerson) = GuideSheet({ p.name }, { "Wants to be your friend" }) {
        text("Only accept people you know. Friends can see when you are online and what you play, and your IP address unless you use relays only.")
        foot(MenuItem("Accept", null, "check") { NetHub.command("accept", "id" to p.id); b.back() }, MenuItem("Decline", null, "close") { NetHub.command("decline", "id" to p.id); b.back() })
        foot(MenuItem("Block", null, "bin") { NetHub.command("block", "id" to p.id); b.back() })
    }

    /** [with]: a friend or "party". */
    private fun chatSheet(b: GuideBuilder, with: String): GuideSheet {
        val group = with == "party"
        fun person() = NetHub.state?.friends?.firstOrNull { it.id == with }
        return GuideSheet({ if (group) "Party chat" else person()?.name ?: "No longer a friend" }, {
            if (group) NetHub.state?.party?.let { "${it.members.size} here" } ?: "The party is over"
            else person()?.let { if (it.online) status(it) + (if (it.relayed) " \u00B7 Relay" else "") else "Offline. Messages can't arrive now." }
        }, tail = true, stamp = { listOf(NetHub.chat(with), person()?.let { listOf(it.name, it.online, it.game) }, NetHub.state?.party?.members?.size) },
            shown = { on -> NetHub.reading = if (on) with else null; if (on) NetHub.load(with) }) {
            val all = NetHub.chat(with)
            if (all == null) text("Loading\u2026") else if (all.isEmpty()) text("No messages yet. They only arrive while you are both online.")
            var last: String? = null
            for (m in all.orEmpty()) { bubble(this, m, group && m.from != last); last = m.from }
            val more = MenuItem("Older", null, "back") { NetHub.load(with, older = true) }.takeIf { !all.isNullOrEmpty() && all.size % 50 == 0 }
            val write = MenuItem("Write", null, "chat") {
                a.glassInput(if (group) "To the party" else "To ${person()?.name ?: "your friend"}", "Message", "", 500, "Send", sentences = true) { NetHub.say(with, it) }
            }.takeIf { if (group) NetHub.state?.party != null else person() != null }
            val options = MenuItem("More", null, "gear") { b.open(personSheet(b, with)) }.takeIf { person() != null }
            val items = listOfNotNull(write, options, more)
            if (items.isNotEmpty()) foot(*items.toTypedArray())
        }
    }

    private fun bubble(s: SheetBuilder, m: NetMessage, named: Boolean) {
        val state = NetHub.state
        val mine = m.from == state?.me?.id
        s.view(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (mine) Gravity.END else Gravity.START
            if (named && !mine) addView(a.label(m.name ?: state?.nameOf(m.from) ?: "Someone", 11f, 650, INK_MUTED).apply { setPadding(a.dp(12), a.dp(6), 0, a.dp(4)) })
            addView(a.label(m.text, 14f, 450, if (mine) BG else INK, Int.MAX_VALUE).apply {
                setLineSpacing(0f, 1.2f)
                maxWidth = a.dp(238)
                setPadding(a.dp(13), a.dp(9), a.dp(13), a.dp(10))
                background = GradientDrawable().apply { cornerRadius = 17 * resources.displayMetrics.density; setColor(if (!mine) 0x29FFFFFF else if (m.status == "delivered") 0xF2FFFFFF.toInt() else 0x8CFFFFFF.toInt()) }
                contentDescription = "${if (mine) "You" else m.name ?: state?.nameOf(m.from)}: ${m.text}"
            }, LinearLayout.LayoutParams(-2, -2))
            if (mine && m.status != "delivered") addView((if (m.status == "sending") a.label("Sending\u2026", 11f, 550, INK_MUTED) else a.label("Not delivered", 11f, 550, ACCENT)).apply { setPadding(0, a.dp(4), a.dp(6), 0) })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = a.dp(6) })
    }

    private fun personSheet(b: GuideBuilder, id: String): GuideSheet {
        fun person() = NetHub.state?.friends?.firstOrNull { it.id == id }
        return GuideSheet({ person()?.name ?: "No longer a friend" }, { person()?.let(::status) }) {
            val p = person() ?: return@GuideSheet
            val party = NetHub.state?.party
            if (party != null && party.host != NetHub.state?.me?.id) text("Only the host of your party can invite others.")
            else if (p.online) {
                play(p.id) { row(it) }?.let { text(it) }
                if (party?.members?.any { it.id == id } != true) row(MenuItem("Invite to party", null, "party") { toParty(p.id) })
            } else text("You can invite ${p.name} when they are online.")
            row(MenuItem("Remove friend", null, "close") { b.open(ask("Remove ${p.name}?", "You disappear from each other's lists.", "Remove", b) { NetHub.command("remove", "id" to id); b.back(); b.back(); b.back() }) })
            row(MenuItem("Block", null, "bin") { b.open(ask("Block ${p.name}?", "They are removed and can't reach you. Adding their code again ends the block.", "Block", b) { NetHub.command("block", "id" to id); b.back(); b.back(); b.back() }) })
        }
    }

    private fun toParty(id: String) {
        // Starts a party if there is none.
        NetHub.command("party_invite", "id" to id)
        toast("Inviting to the party")
    }

    private fun inviteSheet(b: GuideBuilder) = GuideSheet({ "Invite a friend" }, { "Friends who are online" }) {
        val s = NetHub.state
        val here = s?.party?.members.orEmpty().map { it.id }
        val open = s?.friends.orEmpty().filter { it.online && it.id !in here }.sortedBy { it.name.lowercase() }
        if (open.isEmpty()) text("Nobody else is online right now.")
        for (p in open) row(MenuItem(p.name, p.game, "friends") { toParty(p.id); b.back() })
    }

    private fun ask(title: String, text: String, yes: String, b: GuideBuilder, act: () -> Unit) = GuideSheet({ title }) {
        text(text)
        foot(MenuItem(yes, null, "check", act), MenuItem("Cancel") { b.back() })
    }

    // ------------------------------------------------------------ joining a game

    private fun join(i: NetInvite, all: Boolean = false) {
        if (i.system == null) { NetHub.command("party_accept", "id" to i.id); return }
        if (i.system !in GameHash.TOGETHER) { a.glassMessage("This does not work yet", "Playing ${i.system.label} games together is not possible yet."); return }
        if (host.playing) leaveFor(i) else find(i, i.system, all)
    }

    /** The library finds and starts the other game, because this one has to end first. */
    private fun leaveFor(i: NetInvite) {
        host.hold(true)
        a.glassMessage("Join ${NetHub.state?.nameOf(i.from) ?: "your friend"}?", "${i.title} \u00B7 ${i.system?.label}\n\nThis closes the game you are playing now. Save your place first.",
            "Join", "Cancel", onCancel = { host.hold(false) }) {
            host.hold(false)
            a.startActivity(Intent(a, MainActivity::class.java).putExtra(JOIN, i.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())
        }
    }

    /** Looks for the same game in the library and starts it. */
    private fun find(i: NetInvite, system: Sys, all: Boolean) {
        host.closeGuide()
        if (!Store.hasAccess(a)) { a.glassMessage("No file access yet", "Allow DualWield to read your games first, then join again."); return }
        val stop = AtomicBoolean()
        val wait = a.glassMessage("Looking for the game", "${i.title} \u00B7 ${system.label}\n\nLarge games take a while the first time.", "Cancel", onCancel = { stop.set(true) }) { stop.set(true) }
        thread {
            val r = runCatching { GameHash.find(a.applicationContext, i, all) { stop.get() || a.isDestroyed } }
            a.runOnUiThread {
                if (stop.get() || a.isFinishing || a.isDestroyed) return@runOnUiThread
                wait.dismiss()
                val found = r.getOrNull()
                when {
                    found == null -> a.glassMessage("That did not work", "Your games could not be read.")
                    NetHub.invites.none { it.id == i.id } -> over()
                    found.game != null -> { NetHub.command("game_accept", "id" to i.id, "sha" to i.sha); host.launch(found.game, i.id) }
                    found.unread > 0 -> a.glassMessage("You don't seem to have this game", "No ${system.label} game with the name \u201C${i.title}\u201D in your library is the same file. " +
                        "Large games with other names were not compared yet: ${found.unread}. That can take several minutes.", "Compare all", "Close") { join(i, all = true) }
                    else -> a.glassMessage("You don't have this game", "\u201C${i.title}\u201D (${system.label}) is not in your library, or your file is another version. " +
                        "Both of you need the same file. DualWield does not send games.")
                }
            }
        }
    }

    private fun over() { a.glassMessage("This invite is over", "Ask your friend for a new one.") }

    // ------------------------------------------------------------ links

    private var opened: NetCode.Link? = null
    private var joining: String? = null

    /** For the library, in onCreate without a saved state and in onNewIntent: friend and party links, and invites accepted in a game. */
    fun take(i: Intent) {
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (i.action == Intent.ACTION_VIEW) {
            opened = NetCode.link(i.data)
            i.action = Intent.ACTION_MAIN
            i.data = null
        }
        joining = runCatching { i.getStringExtra(JOIN) }.getOrNull()
        i.removeExtra(JOIN)
        answer()
    }

    /** Waits until the activity is visible and the network has answered. */
    private fun answer() {
        if (stopped || (opened == null && joining == null) || (NetHub.present && NetHub.state == null)) return
        val l = opened; val id = joining
        opened = null; joining = null
        host.closeGuide()
        if (l != null) link(l)
        if (id != null) NetHub.invites.firstOrNull { it.id == id }?.let { join(it) } ?: over()
    }

    /** Never does anything without a yes. Nothing from the link is shown but the checked code. */
    private fun link(l: NetCode.Link) {
        if (!NetHub.present) { a.glassMessage("DualWield Network", MISSING); return }
        when {
            l.friend != null && l.friend == NetHub.state?.code -> a.glassMessage("Your own link", "Send this link to a friend. It adds you to their list.")
            l.friend != null -> a.glassMessage("Add this friend?", "Code ${NetCode.short(l.friend)}\n\nThey get a request with your name. If they accept, you see each other's games and online state, " +
                "and each other's IP address unless you use relays only.", "Add friend", "Cancel") { turnedOn { ask(l.friend) } }
            l.party != null -> a.glassMessage("Join this party?", "Everybody in it sees your name, and your IP address unless you use relays only. Only join parties of people you know.", "Join", "Cancel") {
                turnedOn { NetHub.command("party_accept", "ticket" to l.party); host.openParty() }
            }
            else -> a.glassMessage("This link does not work", "It is damaged or not complete. Ask your friend for a new one.")
        }
    }

    private fun turnedOn(then: () -> Unit) {
        if (NetHub.state?.on == true) { then(); return }
        a.glassMessage("Turn on DualWield Network?", INTRO, "Turn on", "Not now") { askName { NetHub.command("on"); then() } }
    }

    // ------------------------------------------------------------ small things

    private fun toast(s: String) { if (!stopped) Toast.makeText(a, s, if (s.length > 40) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show() }

    private fun copy(code: String) {
        a.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("DualWield friend code", code))
        toast("Copied")
    }

    private fun shareCode(code: String) = share("Add me on DualWield: ${NetCode.friendLink(code)}\n\nOr enter this code in DualWield: $code")

    private fun share(text: String) {
        val send = Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)
        runCatching { a.startActivity(send, ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()) }.onFailure { toast("Sharing does not work on this device") }
    }
}

/** Black on white with the empty border that scanners need. */
@SuppressLint("ViewConstructor")
private class QrView(c: Context, private val qr: Qr) : View(c) {
    private val ink = Paint().apply { color = Color.BLACK }

    init {
        background = GradientDrawable().apply { cornerRadius = c.dp(14).toFloat(); setColor(Color.WHITE) }
        contentDescription = "QR code with your friend link"
    }

    override fun onDraw(c: Canvas) {
        // Whole pixels, so all squares have the same size.
        val m = min(width, height) / (qr.size + 8)
        val x0 = (width - m * qr.size) / 2; val y0 = (height - m * qr.size) / 2
        for (y in 0 until qr.size) for (x in 0 until qr.size) if (qr.dark(x, y))
            c.drawRect((x0 + x * m).toFloat(), (y0 + y * m).toFloat(), (x0 + (x + 1) * m).toFloat(), (y0 + (y + 1) * m).toFloat(), ink)
    }
}

/** News at the top of the library or the game. It goes away by itself, and what it is about stays in the guide. */
@SuppressLint("ViewConstructor")
internal class NetBanner(c: Context, icon: String, title: String, text: String, private val hint: String?, val valid: () -> Boolean,
    private val actions: List<Pair<String, () -> Unit>>, private val gone: () -> Unit) : LinearLayout(c) {
    init {
        gravity = Gravity.CENTER_VERTICAL
        background = c.glassPanel()
        isClickable = true
        isFocusable = false
        setPadding(c.dp(18), c.dp(10), c.dp(12), c.dp(10))
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        addView(ImageView(c).apply { setImageDrawable(IconDrawable(icon, ACCENT)) }, LayoutParams(c.dp(24), c.dp(24)).apply { marginEnd = c.dp(14) })
        addView(LinearLayout(c).apply {
            orientation = VERTICAL
            addView(c.label(title, 15f, 650, lines = 2))
            addView(c.label(text, 12f, 450, INK_MUTED).apply { setPadding(0, c.dp(5), 0, 0) })
            if (hint == null) addView(c.label("Or answer in the menu", 11f, 450, INK_MUTED).apply { setPadding(0, c.dp(4), 0, 0) })
        }, LayoutParams(0, -2, 1f))
        actions.forEachIndexed { i, (name, act) ->
            addView(c.pill(if (i == 0 && hint != null) "$hint  $name" else name) { gone(); act() }.apply {
                isFocusable = false
                isSelected = i == 0
                minHeight = c.dp(44)
                setPadding(c.dp(15), c.dp(8), c.dp(15), c.dp(8))
            }, LayoutParams(-2, -2).apply { marginStart = c.dp(8) })
        }
    }

    private val end = Runnable { gone() }

    fun first() { Feedback.give(Feedback.Kind.TAP); gone(); actions.first().second() }

    @Suppress("DEPRECATION")
    private fun topOf(i: WindowInsets?) = maxOf(i?.systemWindowInsetTop ?: 0, i?.displayCutout?.safeInsetTop ?: 0)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        translationY = -context.dp(120).toFloat()
        animate().translationY(topOf(rootWindowInsets) + context.dp(12).toFloat()).setDuration(320).setInterpolator(DecelerateInterpolator(2f)).start()
        postDelayed(end, 12_000)
    }

    override fun onDetachedFromWindow() { removeCallbacks(end); super.onDetachedFromWindow() }

    override fun onMeasure(w: Int, h: Int) =
        super.onMeasure(MeasureSpec.makeMeasureSpec(min(MeasureSpec.getSize(w) - context.dp(24), context.dp(520)), MeasureSpec.EXACTLY), h)
}

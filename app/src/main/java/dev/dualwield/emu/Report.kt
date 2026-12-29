package dev.dualwield.emu

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Sends the latest log as an issue to DualWield's GitHub page, where everyone can read it. An app can not hold a key
 * for that itself, because anyone could take it out. So the browser opens with the report filled in, or the report
 * goes out directly with a key that the user made and that only this device has.
 */
object Report {
    private const val LIMIT = 60_000    // GitHub takes 65,536 characters
    private const val URL_LIMIT = 7_500

    // Not in the normal settings, which are part of the log.
    private fun store(c: Context) = c.getSharedPreferences("github", Context.MODE_PRIVATE)
    fun key(c: Context): String? = store(c).getString("key", null)
    fun setKey(c: Context, key: String?) { store(c).edit().putString("key", key).commit() }

    /** GitHub's page for a new key, with the name and the one permission filled in. The user picks the repository there. */
    const val KEY_PAGE = "https://github.com/settings/personal-access-tokens/new?name=DualWield%20reports&description=Sends%20DualWield%20logs%20as%20issues&target_name=quantex-industries&expires_in=90&issues=write"

    private val FILE = Regex("[^/\\n:=\"']*\\.(xci|nsp|nsz|xcz|nro|nup|nx|xiso|xex|zar|nds|gba|gb|gbc|z64|n64|v64|iso|chd|cso|bin|cue|zip|7z|sav)\\b", RegexOption.IGNORE_CASE)
    private val FOLDER = Regex("(/storage|/sdcard|/mnt|content:/)/[^\\n,\"']*")
    private val BUILD = Regex("/home/\\S+?/src/")
    private val SECRET = Regex("(gh[a-z]_|github_pat_)\\w+|[\\w.+-]+@[\\w-]+\\.[\\w.]+")
    private val ADDRESS = Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b")
    private val APP = Regex("/data/app/\\S*/")
    private val CONTROLLER = Regex("(Controller \\d+: ).*(, vendor)")

    /** Takes out what could point to a person or name a game. */
    fun clean(text: String, names: Collection<String>): String {
        var t = text
        for (n in names.filter { it.trim().length > 2 }.sortedByDescending { it.length }) t = t.replace(n.trim(), "[game]", true)
        t = CONTROLLER.replace(t, "$1controller$2")
        t = APP.replace(t, "")
        t = FOLDER.replace(t, "[file]")
        t = FILE.replace(t, "[file]")
        t = BUILD.replace(t, "")
        t = SECRET.replace(t, "[removed]")
        t = ADDRESS.replace(t, "[address]")
        return t.replace("switch", "SW", true)
    }

    /** Off the main thread. */
    fun text(c: Context): String {
        val games = Logs.games()
        val newest = games.firstOrNull()?.readLines().orEmpty()
        val names = games.mapNotNull { f -> f.useLines { it.firstOrNull() } } + listOf(false, true).flatMap { SwitchMods.games(File(Switch.dir(it), "games.tsv")).values }
        val setup = if (newest.isEmpty()) Logs.setup(c).lines() else newest.drop(1).takeWhile { !STAMP.containsMatchIn(it) }
        val events = newest.filter { STAMP.containsMatchIn(it) && !NOISE.containsMatchIn(it) }
        val crash = Logs.systemLog().lines().filter { CRASH.containsMatchIn(it) }.takeLast(60)
        val engine = listOf(File(Switch.dir(false), "log/eden_log.txt"), File(Switch.dir(true), "log/eglantine_log.txt")).maxByOrNull { it.lastModified() }?.takeIf { it.isFile && games.isNotEmpty() && it.lastModified() >= games.first().lastModified() - 600_000 }
            ?.useLines { l -> l.filter { "<Error>" in it || "<Critical>" in it }.map { it.substringAfter("] ").take(240) }.distinct().take(30).toList() }.orEmpty()
        val out = buildString {
            appendLine("DualWield ${Update.version(c)}")
            appendLine(setup.filter { "AXIS_" !in it && !it.startsWith("Setting controls") && it.isNotBlank() }.joinToString("\n") { it.take(300) })
            if (crash.isNotEmpty()) appendLine("\n== Crash ==\n${crash.joinToString("\n") { it.take(300) }}")
            // Without names, codes or addresses.
            val net = File(c.filesDir, "net/net.log")
            if (net.isFile) appendLine("\n== Network ==\n${net.readLines().takeLast(60).joinToString("\n")}")
            if (engine.isNotEmpty()) appendLine("\n== Engine ==\n${engine.joinToString("\n")}")
            if (events.isNotEmpty()) appendLine("\n== Last game ==\n${(events.take(40) + events.drop(40).takeLast(260)).joinToString("\n") { it.take(300) }}")
        }
        return clean(out, names).replace("```", "'''").take(LIMIT)
    }
    private val STAMP = Regex("^\\d\\d:\\d\\d:\\d\\d\\.\\d{3} ")
    private val NOISE = Regex("^\\S+ (Axes|Key) ")
    private val CRASH = Regex("Fatal signal|Abort message|#\\d\\d pc |AndroidRuntime|libc\\+\\+abi")

    private fun title(note: String) = "Report: " + (note.lineSequence().first().trim().take(60).ifEmpty { "log" })
    private fun body(note: String, log: String) = (if (note.isBlank()) "" else note.trim() + "\n\n") + "```\n$log\n```"

    /** Returns the address of the new issue. */
    fun post(key: String, note: String, log: String): String {
        val issue = JSONObject().put("title", title(note)).put("body", body(note, log)).put("labels", JSONArray().put("bug"))
        val (code, text) = GitHub.ask("${GitHub.API}/issues", issue, key)
        check(code == 201) { when (code) {
            401, 403, 404 -> "GitHub did not accept your key. It may have expired, or it lacks the permission to write issues. Make a new one under Automatic sending."
            else -> "GitHub answered with error $code."
        } }
        return JSONObject(text).getString("html_url")
    }

    /** The new issue page with as much of the report as fits into an address. The whole report is on the clipboard. */
    fun page(note: String, log: String): Uri {
        var short = log
        while (true) {
            val b = body(note.take(1500), if (short.length < log.length) "$short\n(shortened)" else short) +
                if (short.length < log.length) "\n\nWhole report (it is on your clipboard, please paste it here):\n\n" else ""
            val u = Uri.parse("https://github.com/${GitHub.REPO}/issues/new").buildUpon().appendQueryParameter("title", title(note)).appendQueryParameter("body", b).build()
            if (u.toString().length <= URL_LIMIT || short.length < 200) return u
            short = short.take(short.length * 4 / 5)
        }
    }
}

/** Settings > Report a problem. */
fun Activity.reportMenu(selected: Int = 0, back: () -> Unit) {
    val direct = Report.key(this) != null
    var stay = false
    fun then(f: () -> Unit) { stay = true; window.decorView.post { if (!isFinishing) f() } }
    glassMenu("Report a problem", listOf(
        MenuItem("Send report", if (direct) "Automatic" else "Opens GitHub", "link") { then { reportNote() } },
        MenuItem("Read the report first", null, "info") { then { withReport { log -> glassMessage("Report", log, "Send", "Back", onCancel = { reportMenu(1, back) }) { reportNote() } } } },
        MenuItem("Automatic sending", if (direct) "On" else "Off", "check") { then { reportKey { reportMenu(2, back) } } },
    ), "Sends the log of your last game to DualWield's page on GitHub, where everyone can read it. Names of games, files and controllers are taken out. Nothing is sent before you press Send.",
        selected) { window.decorView.post { window.decorView.post { if (!stay) back() } } }
}

private fun Activity.withReport(use: (String) -> Unit) = thread {
    val r = runCatching { Report.text(this) }
    runOnUiThread { if (!isFinishing) r.onSuccess(use).onFailure { glassMessage("The report could not be made", it.message ?: "Unknown error") } }
}

private fun Activity.ask(title: String, hint: String, positive: String, secret: Boolean, done: (String) -> Unit) {
    val box = EditText(this).apply {
        this.hint = hint
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        // Without this the keyboard covers the whole screen in landscape, also the buttons.
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or if (secret) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_SEND
    }
    val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title).setView(box)
        .setPositiveButton(positive) { _, _ -> done(box.text.toString().trim()) }.setNegativeButton("Cancel", null).show()
    box.setOnEditorActionListener { _, _, _ -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
    box.requestFocus()
}

private fun Activity.reportNote() = ask("What went wrong?", "Optional. Everyone can read this.", "Send", false) { note ->
    withReport { log ->
        val key = Report.key(this)
        if (key != null) {
            val app = applicationContext
            Toast.makeText(app, "Sending the report", Toast.LENGTH_SHORT).show()
            thread {
                val r = runCatching { Report.post(key, note, log) }
                runOnUiThread { if (!isFinishing) r.onSuccess { url -> glassMessage("Report sent", url, "Open", "Close") { open(Uri.parse(url)) } }
                    .onFailure { glassMessage("The report was not sent", it.message ?: "Unknown error") } }
            }
        } else {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("DualWield report", "```\n$log\n```"))
            Toast.makeText(this, "Press Create on the GitHub page to send it. The whole report is copied too.", Toast.LENGTH_LONG).show()
            open(Report.page(note, log))
        }
    }
}

private fun Activity.open(uri: Uri) {
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }.onFailure { glassMessage("No browser", "No app on this device can open web pages.") }
}

private fun Activity.reportKey(back: () -> Unit) {
    if (Report.key(this) != null) {
        glassMessage("Turn off automatic sending?", "The key is removed from this device. You can also delete it on GitHub.", "Turn off", "Cancel", onCancel = back) { Report.setKey(this, null); back() }
        return
    }
    glassMenu("Automatic sending", listOf(
        MenuItem("1. Make a key on GitHub", null, "link") { open(Uri.parse(Report.KEY_PAGE)); window.decorView.post { if (!isFinishing) reportKey(back) } },
        MenuItem("2. Paste the key", null, "check") { ask("GitHub key", "github_pat_…", "Save", true) { k ->
            if (k.startsWith("github_pat_") && k.length in 40..300 && k.none { it.isWhitespace() }) { Report.setKey(this, k); back() }
            else glassMessage("That is not a key", "A key from step 1 starts with github_pat_.", onPositive = { reportKey(back) })
        } },
        MenuItem("Back", null, null, back),
    ), "For the owner of DualWield's GitHub page. On the page of step 1 choose \"Only select repositories\", then dualwield. The key only stays on this device. Everyone else can send reports through the browser.")
}

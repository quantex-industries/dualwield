package dev.dualwield.emu

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/** One app in the Store. [file]: the end of the name of its package on the release page. */
class ShopApp(val id: String, val name: String, val maker: String, val line: String, val about: String, val icon: String, val color: Int,
    val repo: String, val packages: List<String>, val file: String = ".apk") {
    val page get() = "https://github.com/$repo/releases"
}

/** The newest release of an app, as its own page describes it. */
class ShopRelease(val tag: String, val url: String, val size: Long, val sha256: String, val notes: String, val date: String)

/**
 * The apps of the Store. Packages come from the release page of each app on GitHub, never from a copy, and Android asks before
 * each installation. Listed are DualWield's own apps, and the apps that DualWield starts or is started by. State is for the main thread.
 */
object Shop {
    enum class State { GET, UPDATE, LOADING, INSTALLING, HERE }

    /** Later apps of DualWield can be added without a new version of this one, but only from the same maker. */
    private const val OWNER = "quantex-industries"
    private const val FEED = "https://raw.githubusercontent.com/$OWNER/dualwield/main/store/apps.json"
    private const val FRESH = 3600_000L
    private const val MOST = 2_000_000_000L

    val dualwield = ShopApp("dualwield", "DualWield", "Quantex Industries", "All your consoles in one app",
        "One library for the games you own, with your friends, clips and saves. Made for handhelds with two screens, and at home on phones too.",
        "handheld", 0xFFFF2D55.toInt(), "$OWNER/dualwield", listOf("dev.dualwield.emu"), "-arm64.apk")

    private val iisu = ShopApp("iisu", "iiSU", "iiSU Network", "A visual home screen for handhelds",
        "A launcher that shows your games with large artwork. DualWield can add itself to iiSU, so iiSU starts your games here. DualWield also uses the artwork you have in iiSU.",
        "shelf", 0xFF27BFE6.toInt(), "iisu-network/iiSU", listOf("com.iisulauncher"))

    private val others = mapOf(
        Sys.X360 to ShopApp("x360", "Xendroid+", "phforner0", "Plays Xbox 360 games",
            "Your Xbox 360 games stay in the DualWield library, and DualWield starts them in this app. Open it once after installing to set it up.",
            "gamepad", 0xFF5FB336.toInt(), "phforner0/Xendroid-Plus", listOf("xendroid.compose.fork", "xendroid.compose")),
        Sys.PS4 to ShopApp("ps4", "Bachata S4", "JICA98", "Plays PS4 games",
            "Your PS4 games stay in the DualWield library, and DualWield starts them in this app. Import each game there once first.",
            "gamepad", 0xFF3F6BFF.toInt(), "JICA98/Bachata-S4", listOf("com.bachatas4.android.github", "com.bachatas4.android")),
        Sys.SWITCH2 to ShopApp("switch2", "Eglantine", "Eglantine Community", "Plays Switch 2 games",
            "Your Switch 2 games stay in the DualWield library, and DualWield starts them in this app.",
            "gamepad", 0xFFE8483F.toInt(), "Eglantine-Community/Eglantine", listOf("dev.eglantine.eglantine_emulator"), "_android-arm64.apk"),
    )

    /** The app that plays games of [s], if DualWield does not do it itself. */
    fun of(c: Context, s: Sys) = others[s]?.takeIf { External.app(c, s) != null }
    fun works(c: Context): List<ShopApp> = listOf(iisu) + others.keys.mapNotNull { of(c, it) }

    // ------------------------------------------------------------ what is known

    private val ui = Handler(Looper.getMainLooper())
    private val watchers = LinkedHashSet<() -> Unit>()
    private val releases = HashMap<String, ShopRelease>()
    private var feed: List<ShopApp>? = null
    private var asked = 0L
    /** The app being loaded or installed. */
    private var busy: String? = null
    private var installing = false
    @Volatile private var stop = false
    var percent = 0
        private set
    /** Why the last try for an app did not work. */
    private var problem: Pair<String, String>? = null

    fun watch(f: () -> Unit) { watchers += f }
    fun unwatch(f: () -> Unit) { watchers -= f }
    private fun changed() { for (w in watchers.toList()) w() }

    fun own(): List<ShopApp> = feed.orEmpty()
    fun release(app: ShopApp) = releases[app.id]
    fun problem(app: ShopApp) = problem?.takeIf { it.first == app.id }?.second

    fun installed(c: Context, app: ShopApp): String? = app.packages.firstOrNull { info(c, it) != null }
    fun version(c: Context, app: ShopApp): String? = installed(c, app)?.let { info(c, it)?.versionName }
    private fun info(c: Context, pkg: String) = runCatching { c.packageManager.getPackageInfo(pkg, 0) }.getOrNull()

    fun state(c: Context, app: ShopApp): State {
        if (busy == app.id) return if (installing) State.INSTALLING else State.LOADING
        val pkg = installed(c, app) ?: return State.GET
        val new = releases[app.id] ?: return State.HERE
        // Names of releases follow no rule. So an update is only offered after an installation from here, or if the numbers are plain.
        val i = info(c, pkg) ?: return State.GET
        val known = Store.prefs(c).getString("shop_${app.id}", null)?.split('|')
        val plain = Regex("v?\\d+(\\.\\d+)+")
        val newer = if (known?.size == 2 && known[1] == "${i.longVersionCode}") known[0] != new.tag
            else plain.matches(new.tag) && plain.matches(i.versionName.orEmpty()) && Update.isNewer(new.tag, i.versionName!!.removePrefix("v"))
        return if (newer) State.UPDATE else State.HERE
    }

    /** Asks the release pages, at most once an hour. The answers are kept, because GitHub only allows few questions. */
    fun refresh(c: Context) {
        val app = c.applicationContext
        val now = System.currentTimeMillis()
        if (now - asked in 0 until FRESH) return
        asked = now
        thread {
            val list = runCatching { feed(kept(app, "feed", FEED)) }.getOrNull()
            ui.post { if (list != null) feed = list; changed() }
            for (a in works(app) + list.orEmpty()) {
                val r = runCatching { find(app, a) }.getOrNull()
                if (r != null) ui.post { releases[a.id] = r; changed() }
            }
            if (list == null) ui.post { asked = 0 }
        }
    }

    private fun kept(c: Context, name: String, url: String): String {
        val file = File(File(c.cacheDir, "store").apply { mkdirs() }, "$name.json")
        if (System.currentTimeMillis() - file.lastModified() in 0 until FRESH) return file.readText()
        val r = runCatching { GitHub.ask(url) }
        val (code, text) = r.getOrNull() ?: if (file.isFile) return file.readText() else throw r.exceptionOrNull()!!
        if (code != 200) {
            if (file.isFile) return file.readText()
            error(if (code == 403 || code == 429) "GitHub is busy. Try again in an hour." else "GitHub answered with error $code.")
        }
        val part = File(file.path + ".part")
        part.writeText(text)
        part.renameTo(file)
        return text
    }

    private fun feed(text: String): List<ShopApp> {
        val all = JSONObject(text).getJSONArray("apps")
        return (0 until minOf(all.length(), 50)).mapNotNull { i -> runCatching {
            val o = all.getJSONObject(i)
            fun text(k: String, max: Int) = NetText.text(o.optString(k), max)
            val id = o.getString("id"); val repo = o.getString("repo"); val pkg = o.getString("package")
            check(Regex("[a-z0-9-]{1,40}").matches(id) && Regex("$OWNER/[A-Za-z0-9._-]{1,80}").matches(repo) && Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+").matches(pkg))
            ShopApp("own-$id", text("name", 40).ifEmpty { id }, "Quantex Industries", text("line", 80), text("about", 1500), text("icon", 20).ifEmpty { "handheld" },
                runCatching { android.graphics.Color.parseColor(o.optString("color")) }.getOrDefault(0xFFFF2D55.toInt()), repo, listOf(pkg), o.optString("file", ".apk"))
        }.getOrNull() }
    }

    private fun find(c: Context, app: ShopApp): ShopRelease? {
        val all = JSONArray(kept(c, app.id, "https://api.github.com/repos/${app.repo}/releases?per_page=15"))
        for (i in 0 until all.length()) {
            val r = all.getJSONObject(i)
            if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue
            val files = r.getJSONArray("assets")
            for (j in 0 until files.length()) {
                val f = files.getJSONObject(j)
                val sum = f.optString("digest").removePrefix("sha256:")
                val url = f.getString("browser_download_url")
                if (f.getString("name").endsWith(app.file) && sum.length == 64 && url.startsWith("https://github.com/${app.repo}/", true) && f.getLong("size") in 1..MOST)
                    return ShopRelease(r.getString("tag_name"), url, f.getLong("size"), sum, r.optString("body"), r.optString("published_at").take(10))
            }
        }
        return null
    }

    // ------------------------------------------------------------ loading and installing

    fun cancel() { stop = true }

    /** Loads the newest package and hands it to Android, which asks the user. */
    fun get(c: Context, app: ShopApp) {
        // Android does not always say that its question was left without an answer.
        if (busy != null && !installing) { problem = app.id to "Another app is still loading."; changed(); return }
        val ctx = c.applicationContext
        busy = app.id; installing = false; percent = 0; problem = null; stop = false
        changed()
        thread {
            val file = File(File(ctx.cacheDir, "store").apply { mkdirs() }, "app.apk")
            val error = runCatching {
                check("arm64-v8a" in Build.SUPPORTED_ABIS) { "${app.name} does not run on this device." }
                val r = find(ctx, app) ?: error("${app.name} has no download for Android right now.")
                load(ctx, r, file)
                val info = ctx.packageManager.getPackageArchiveInfo(file.path, 0)
                check(info != null && info.packageName in app.packages) { "The download is not ${app.name}, so it was not installed." }
                ui.post { releases[app.id] = r; installing = true; changed() }
                install(ctx, app, r, info.packageName, info.longVersionCode, file)
            }.exceptionOrNull()
            file.delete()
            if (error != null) ui.post { done(app.id, if (stop) null else error.message ?: "Unknown error") }
        }
    }

    internal fun done(id: String, why: String?) {
        if (busy == id) { busy = null; installing = false }
        problem = why?.let { id to it }
        changed()
    }

    private fun load(c: Context, r: ShopRelease, file: File) {
        // The package, Android's copy of it while it installs, and the installed app.
        check(c.cacheDir.usableSpace > r.size * 4) { "There is not enough free storage. About ${r.size * 4 / 1_000_000} MB are needed for a moment." }
        val d = MessageDigest.getInstance("SHA-256")
        val net = URL(r.url).openConnection() as HttpURLConnection
        try {
            net.connectTimeout = 15_000
            net.readTimeout = 30_000
            net.setRequestProperty("User-Agent", "DualWield")
            check(net.responseCode == 200) { "The download page answered with error ${net.responseCode}." }
            net.inputStream.use { input -> file.outputStream().use { out ->
                val buf = ByteArray(65536)
                var done = 0L
                while (true) {
                    check(!stop) { "Stopped" }
                    val n = input.read(buf)
                    if (n < 0) break
                    done += n
                    if (done > r.size) break
                    out.write(buf, 0, n); d.update(buf, 0, n)
                    val p = (done * 100 / r.size).toInt()
                    if (p != percent) ui.post { if (percent != p) { percent = p; changed() } }
                }
            } }
        } catch (e: IOException) {
            error("The download stopped. Check the internet connection and try again.")
        } finally { net.disconnect() }
        check(d.digest().joinToString("") { "%02x".format(it) } == r.sha256) { "The download is damaged, so it was not installed. Try again." }
    }

    private fun install(c: Context, app: ShopApp, r: ShopRelease, pkg: String, code: Long, file: File) {
        val installer = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(pkg)
        params.setSize(file.length())
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            s.openWrite("app", 0, file.length()).use { out -> file.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            // Android adds the result to this intent, so it has to be mutable. It only reaches this app.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(c, id, Intent(c, ShopReceiver::class.java).putExtra("app", app.id).putExtra("name", app.name).putExtra("known", "${r.tag}|$code"), flags).intentSender)
        }
    }
}

class ShopReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val id = i.getStringExtra("app") ?: return
        val name = i.getStringExtra("name")
        when (val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                runCatching { c.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { Shop.done(id, "Android could not ask for the installation. Try again.") }
            }
            PackageInstaller.STATUS_SUCCESS -> { Store.prefs(c).edit().putString("shop_$id", i.getStringExtra("known")).commit(); Shop.done(id, null) }
            PackageInstaller.STATUS_FAILURE_ABORTED -> Shop.done(id, null)
            else -> Shop.done(id, when (status) {
                PackageInstaller.STATUS_FAILURE_STORAGE -> "There is not enough free storage."
                PackageInstaller.STATUS_FAILURE_CONFLICT -> "The $name on this device comes from another source, so Android refused this one. You would have to remove it first, and lose its data."
                PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "$name does not run on this device."
                else -> "Android could not install it: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "code $status"}"
            })
        }
    }
}

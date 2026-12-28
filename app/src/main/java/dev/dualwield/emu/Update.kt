package dev.dualwield.emu

import android.app.Activity
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** DualWield's page on GitHub. Nothing here runs unless the user or the update check asks for it. */
object GitHub {
    const val REPO = "quantex-industries/dualwield"
    const val API = "https://api.github.com/repos/$REPO"

    /** Status and text of the answer. */
    fun ask(url: String, body: JSONObject? = null, key: String? = null): Pair<Int, String> {
        val net = URL(url).openConnection() as HttpURLConnection
        try {
            net.connectTimeout = 15_000
            net.readTimeout = 30_000
            net.setRequestProperty("User-Agent", "DualWield")
            net.setRequestProperty("Accept", "application/vnd.github+json")
            if (key != null) net.setRequestProperty("Authorization", "Bearer $key")
            if (body != null) {
                net.doOutput = true
                net.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                net.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = net.responseCode
            return code to ((if (code < 400) net.inputStream else net.errorStream)?.bufferedReader()?.use { it.readText() } ?: "")
        } catch (e: IOException) {
            error("GitHub could not be reached. Check the internet connection and try again.")
        } finally { net.disconnect() }
    }
}

/** Updates from the releases on GitHub. Android only accepts them if they are signed with the same key as this app. */
object Update {
    class Release(val version: String, val url: String, val size: Long, val sha256: String)

    private const val AUTO = "update_auto"
    private const val CHECKED = "update_checked"
    private const val INSTALLING = "update_installing"

    fun auto(c: Context) = Store.prefs(c).getBoolean(AUTO, true)
    fun setAuto(c: Context, on: Boolean) { Store.prefs(c).edit().putBoolean(AUTO, on).commit() }
    fun version(c: Context): String = c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "0"

    /** Every six hours at most, when the library opens. */
    fun isDue(c: Context) = auto(c) && System.currentTimeMillis() - Store.prefs(c).getLong(CHECKED, 0) !in 0 until 6 * 3600_000L

    /** The version that was just installed, once. */
    fun finished(c: Context): String? {
        val v = Store.prefs(c).getString(INSTALLING, null) ?: return null
        if (v != version(c)) return null
        Store.prefs(c).edit().remove(INSTALLING).commit()
        File(c.cacheDir, "update.apk").delete()
        return v
    }

    private fun parts(v: String) = v.removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: 0 }
    fun isNewer(a: String, b: String): Boolean {
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) (x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }).let { if (it != 0) return it > 0 }
        return false
    }

    /** The newest release that fits this device and is newer than this app, or null. */
    fun find(c: Context): Release? {
        val (code, text) = GitHub.ask("${GitHub.API}/releases?per_page=20")
        check(code == 200) { if (code == 403 || code == 429) "GitHub is busy. Try again in an hour." else "GitHub answered with error $code." }
        Store.prefs(c).edit().putLong(CHECKED, System.currentTimeMillis()).commit()
        if ("arm64-v8a" !in Build.SUPPORTED_ABIS) return null
        val all = JSONArray(text)
        var best: Release? = null
        for (i in 0 until all.length()) {
            val r = all.getJSONObject(i)
            val v = r.getString("tag_name").removePrefix("v")
            if (r.optBoolean("draft") || !isNewer(v, best?.version ?: version(c))) continue
            val files = r.getJSONArray("assets")
            for (j in 0 until files.length()) {
                val f = files.getJSONObject(j)
                val sum = f.optString("digest").removePrefix("sha256:")
                if (f.getString("name").endsWith("-arm64.apk") && sum.length == 64)
                    best = Release(v, f.getString("browser_download_url"), f.getLong("size"), sum)
            }
        }
        return best
    }

    fun download(c: Context, r: Release, progress: (Int) -> Unit): File {
        val file = File(c.cacheDir, "update.apk")
        if (file.length() == r.size && sum(file) == r.sha256) return file
        // Android keeps the package, a copy while it installs, and the unpacked engines.
        check(c.cacheDir.usableSpace > r.size * 5) { "There is not enough free storage. The update needs about ${r.size * 5 / 1_000_000} MB for a moment." }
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
                    val n = input.read(buf)
                    if (n < 0) break
                    done += n
                    if (done > r.size) break
                    out.write(buf, 0, n)
                    progress((done * 100 / r.size).toInt())
                }
            } }
        } catch (e: IOException) {
            file.delete()
            error("The update could not be downloaded. Check the internet connection and try again.")
        } finally { net.disconnect() }
        if (sum(file) != r.sha256) { file.delete(); error("The download is damaged, so it was not installed. Try again.") }
        return file
    }

    private fun sum(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val buf = ByteArray(65536); while (true) { val n = i.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    fun mayInstall(c: Context) = c.packageManager.canRequestPackageInstalls()

    /** Installing ends all of DualWield, also a running game. */
    fun isGameOpen(c: Context) = c.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().any { it.processName == "${c.packageName}:game" }

    /** Told about a problem while the app still runs. After success this process ends. */
    @Volatile var failed: ((String) -> Unit)? = null

    fun install(c: Context, file: File, r: Release) {
        val info = c.packageManager.getPackageArchiveInfo(file.path, 0)
        check(info?.packageName == c.packageName) { "The download is not DualWield, so it was not installed." }
        val installer = c.packageManager.packageInstaller
        for (s in installer.mySessions) runCatching { installer.abandonSession(s.sessionId) }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        params.setSize(file.length())
        // Android decides whether it still asks the user.
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            s.openWrite("DualWield", 0, file.length()).use { out -> file.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            Store.prefs(c).edit().putString(INSTALLING, r.version).commit()
            // Android adds the result to this intent, so it has to be mutable. It only reaches this app.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(c, id, Intent(c, InstallReceiver::class.java), flags).intentSender)
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                runCatching { c.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> Update.failed?.invoke(when (status) {
                PackageInstaller.STATUS_FAILURE_STORAGE -> "There is not enough free storage for the update."
                PackageInstaller.STATUS_FAILURE_CONFLICT -> "Android refused the update, because this DualWield was signed with another key. Remove the app and install the new one by hand. Saves in the DualWield folder stay."
                else -> "Android could not install the update: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "code $status"}"
            })
        }
    }
}

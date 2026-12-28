package dev.dualwield.emu

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.view.Display
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/**
 * Entry point for frontends. Accepts VIEW with a content/file URI, or a path in the
 * "rom" extra, plus an optional "system" extra (nds, gba, n64, ps2, switch, switch2, xbox, xbox360, ps4).
 */
class LaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    private fun handle(intent: Intent) {
        if (!Store.hasAccess(this)) {
            Toast.makeText(this, "DualWield needs file access once before it can start games.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        thread {
            val error = runCatching { launch(intent) }.exceptionOrNull()
            runOnUiThread {
                if (error != null) Toast.makeText(this, error.message ?: "The game could not be started.", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun launch(intent: Intent) {
        val extra = listOf("rom", "ROM", "path", "bootPath", "uri").firstNotNullOfOrNull { intent.getStringExtra(it) }
        val file = when {
            intent.data != null -> Store.resolve(this, intent.data!!)
            extra == null -> error("The frontend did not say which game to start.")
            extra.startsWith("content:") || extra.startsWith("file:") -> Store.resolve(this, Uri.parse(extra))
            else -> File(extra).takeIf { it.canRead() }
        } ?: error("DualWield could not open that game file.")
        val sys = Sys.byId(intent.getStringExtra("system")) ?: Sys.detectForLaunch(file)
            ?: error("DualWield could not tell which system ${file.name} is for.")
        start(this, file.canonicalFile, sys, session = intent.getStringExtra("net_session")) // /sdcard and /storage/emulated/0 are the same place
    }

    companion object {
        /**
         * Call off the main thread: waits for a game that is still saving. [slot]: continue from this save, or 0.
         * [session]: to play with others, "host" or the id of the invite. The game finds it in the extra `net_session`.
         */
        fun start(a: Activity, file: File, sys: Sys, slot: Int = 0, session: String? = null) {
            if (sys == Sys.PS2 && !Bios.prepare(a))
                error("PS2 games need a BIOS dumped from your own console. Add it in DualWield > Settings.")
            val app = External.app(a, sys)
            if (app == null && sys.isSwitch) {
                val second = sys == Sys.SWITCH2
                if (!Switch.available(a, second)) error("This build of DualWield has no ${sys.label} engine.")
                if (!Switch.hasKeys(second) && file.extension.lowercase() !in setOf("nro", "nup", "nx")) error("${sys.label} games need the prod.keys dumped from your own console. Add them in DualWield > Settings.")
            }
            // The same game may still be waiting in the background.
            if (app == null && slot == 0 && session == null && running(a) == file) { a.runOnUiThread { show(a) }; return }
            val other = if (app != null) External.intent(a, sys, file) else null
            stopRunning(a)
            Store.played(a, file)
            if (other != null) {
                a.runOnUiThread { runCatching { a.startActivity(other, ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()) }
                    .onFailure { Toast.makeText(a, "${app!!.name} could not start this game.", Toast.LENGTH_LONG).show() } }
                return
            }
            val i = Intent(a, GameActivity::class.java)
                .putExtra("path", file.path).putExtra("system", sys.name).putExtra("slot", slot).putExtra("net_session", session)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // The game always owns the main screen, even when launched from the bottom one.
            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
            a.runOnUiThread { a.startActivity(i, opts) }
        }

        /** The game that is running or paused in the background. */
        fun running(c: Context): File? = if (gamePid(c) == null) null else runCatching { File(mark(c).readText()) }.getOrNull()
        fun mark(c: Context) = File(c.filesDir, "running")

        /** Brings the running game to the front as it was left. */
        private fun show(a: Activity) = a.startActivity(Intent(a, GameActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())

        private fun gamePid(c: Context) = c.getSystemService(ActivityManager::class.java)
            .runningAppProcesses?.firstOrNull { it.processName == "${c.packageName}:game" }?.pid

        private fun stopRunning(c: Context) {
            if (gamePid(c) == null) return
            c.sendBroadcast(Intent(GameActivity.ACTION_STOP).setPackage(c.packageName))
            repeat(80) { if (gamePid(c) == null) return; Thread.sleep(100) }
            gamePid(c)?.let(Process::killProcess)
            Thread.sleep(200)
        }
    }
}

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
 * "rom" extra, plus an optional "system" extra (nds, gba, n64, ps2, switch).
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
        start(this, file.canonicalFile, sys) // /sdcard and /storage/emulated/0 are the same place
    }

    companion object {
        /** Call off the main thread: waits for a game that is still saving. */
        fun start(a: Activity, file: File, sys: Sys) {
            if (sys == Sys.PS2 && !Bios.prepare(a))
                error("PS2 games need a BIOS dumped from your own console. Add it in DualWield > Settings.")
            if (sys == Sys.SWITCH) {
                if (!Switch.available(a)) error("This build of DualWield has no Switch engine.")
                if (!Switch.hasKeys() && !file.extension.equals("nro", true)) error("Switch games need the prod.keys dumped from your own console. Add them in DualWield > Settings.")
            }
            stopRunning(a)
            Store.played(a, file)
            val i = Intent(a, GameActivity::class.java)
                .putExtra("path", file.path).putExtra("system", sys.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // The game always owns the main screen, even when launched from the bottom one.
            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
            a.runOnUiThread { a.startActivity(i, opts) }
        }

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

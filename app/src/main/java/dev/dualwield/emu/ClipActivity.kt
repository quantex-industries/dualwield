package dev.dualwield.emu

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/** See-through. Asks what Android wants to know before a clip, then hands over to [ClipService]. */
class ClipActivity : Activity() {
    private val onlySound get() = intent.getBooleanExtra("sound", false)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null) return  // the question is still open
        val p = getSharedPreferences("clip", MODE_PRIVATE)
        when {
            onlySound -> askSound()
            // Asked once. After a "no" clips simply have no sound; the Share tab can ask again.
            Capture.hasSound(this) || p.getBoolean("asked", false) -> askScreen()
            else -> {
                p.edit().putBoolean("asked", true).apply()
                glassMessage("Sound in clips", "Android only lets DualWield record the sound of your games with the microphone permission. " +
                    "DualWield records its own sound and never uses the microphone.", "Continue", "No sound", onCancel = ::askScreen, onPositive = ::askSound)
            }
        }
    }

    private fun askSound() = requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), SOUND)

    override fun onRequestPermissionsResult(req: Int, names: Array<String>, results: IntArray) {
        if (req != SOUND) return
        if (!onlySound) { askScreen(); return }
        if (!Capture.hasSound(this)) Capture.toast(this, "Clips have no sound. You can allow the microphone permission for DualWield in Android's settings.")
        close()
    }

    @Suppress("DEPRECATION")
    private fun askScreen() {
        val m = getSystemService(MediaProjectionManager::class.java)
        // The whole screen: a single app would only be the library or only the game.
        val i = if (Build.VERSION.SDK_INT >= 34) m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()) else m.createScreenCaptureIntent()
        runCatching { startActivityForResult(i, SCREEN) }.onFailure { Capture.toast(this, "This device can not record its screen."); close() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        if (req != SCREEN) return
        if (result != RESULT_OK || data == null) Capture.toast(this, "No clip: Android records the screen only if you allow it.")
        else runCatching {
            startForegroundService(Intent(this, ClipService::class.java).setAction(ClipService.START)
                .putExtra("result", result).putExtra("data", data).putExtra("title", intent.getStringExtra("title")))
        }.onFailure { Capture.toast(this, "The recording could not start.") }
        close()
    }

    @Suppress("DEPRECATION")
    private fun close() { finish(); overridePendingTransition(0, 0) }

    private companion object { const val SOUND = 1; const val SCREEN = 2 }
}

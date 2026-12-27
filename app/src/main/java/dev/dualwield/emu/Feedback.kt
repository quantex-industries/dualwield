package dev.dualwield.emu

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings

/** Glass sounds (made by scripts/make_sounds.py) and matching taps of the motor for the interface. Main thread only. */
object Feedback {
    /** In rising order of importance: when one press causes several, only the last of these is given. */
    enum class Kind(val sound: Int, val touch: Int) {
        MOVE(R.raw.ui_move, VibrationEffect.EFFECT_TICK),
        TAP(R.raw.ui_tap, VibrationEffect.EFFECT_CLICK),
        TAB(R.raw.ui_tab, VibrationEffect.EFFECT_CLICK),
        OPEN(R.raw.ui_open, VibrationEffect.EFFECT_CLICK),
        BACK(R.raw.ui_back, VibrationEffect.EFFECT_TICK),
        LAUNCH(R.raw.ui_launch, VibrationEffect.EFFECT_HEAVY_CLICK),
    }

    private val main = Handler(Looper.getMainLooper())
    private val touch = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()
    private val ids = HashMap<Kind, Int>()
    private var pool: SoundPool? = null
    private var motor: Vibrator? = null
    private var sounds = false
    private var haptics = false
    private var next: Kind? = null
    private var left = 0L

    fun sounds(c: Context) = Store.prefs(c).getBoolean("ui_sounds", true)
    fun haptics(c: Context) = Store.prefs(c).getBoolean("ui_haptics", true)
    fun setSounds(c: Context, on: Boolean) { Store.prefs(c).edit().putBoolean("ui_sounds", on).commit(); load(c) }
    fun setHaptics(c: Context, on: Boolean) { Store.prefs(c).edit().putBoolean("ui_haptics", on).commit(); load(c) }

    /** Why nothing is felt although the setting is on, if so. */
    fun hapticsState(c: Context): String = when {
        !haptics(c) -> "Off"
        motor?.hasVibrator() != true -> "No motor found"
        @Suppress("DEPRECATION") Settings.System.getInt(c.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0 -> "Touch vibration is off in Android"
        else -> "On"
    }

    /** Reads the settings and the samples, so the first press is not silent. */
    @Suppress("DEPRECATION")
    fun load(c: Context) {
        val app = c.applicationContext
        sounds = sounds(c)
        haptics = haptics(c)
        motor = app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        if (!sounds || pool != null) return
        // Game audio, so the volume keys control it and it never pauses the user's music.
        pool = SoundPool.Builder().setMaxStreams(4).setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
            .also { p -> Kind.entries.forEach { ids[it] = p.load(app, it.sound, 1) } }
    }

    fun give(k: Kind) {
        val waiting = next
        if (waiting == null) main.post { next?.let(::now); next = null }
        if (waiting == null || k > waiting) next = k
    }

    @Suppress("DEPRECATION")
    private fun now(k: Kind) {
        if (sounds) pool?.play(ids[k] ?: 0, 1f, 1f, k.ordinal, 0, 1f)
        if (haptics) runCatching { motor?.vibrate(VibrationEffect.createPredefined(k.touch), touch) }
    }

    /** A menu went away. */
    fun closed() { left = SystemClock.uptimeMillis() }

    /** A menu appeared. One that replaces another, as after changing a setting, adds nothing of its own. */
    fun opened() { if (SystemClock.uptimeMillis() - left > 200) give(Kind.OPEN) }
}

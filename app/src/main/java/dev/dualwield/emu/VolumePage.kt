package dev.dualwield.emu

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build

/** The volume of games and media on the whole device, and the feedback of the interface. */
fun GuideBuilder.volumePage(a: Activity) {
    val audio = a.getSystemService(AudioManager::class.java)
    if (audio == null || audio.isVolumeFixed) note("This device does not let apps change its volume. Use the volume of the TV or the speakers.")
    else {
        line { c ->
            val v = VolumeSlider(c, audio) { rebuild() }
            GuideLine(v, listOf(GuideCell(v, "volume", v::step) { mute(audio, !audio.isStreamMute(MUSIC)); rebuild() }))
        }
        switchRow("Mute", "mute", audio.isStreamMute(MUSIC)) { mute(audio, it); rebuild() }
    }
    heading("Feedback")
    switchRow("Sounds", "sound", Feedback.sounds(a), "Glass sounds in menus") { Feedback.setSounds(a, it); rebuild() }
    val why = Feedback.hapticsState(a).takeIf { it != "On" && it != "Off" }
    switchRow("Haptics", "haptics", Feedback.haptics(a), why ?: "Small taps in menus") { Feedback.setHaptics(a, it); rebuild() }
}

private const val MUSIC = AudioManager.STREAM_MUSIC

private fun mute(audio: AudioManager, on: Boolean) {
    runCatching { audio.adjustStreamVolume(MUSIC, if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0) }
}

/** Follows the volume keys as long as it is on the screen. [muted] is called when the volume was muted or came back. */
@SuppressLint("ViewConstructor")
private class VolumeSlider(c: Context, private val audio: AudioManager, private val muted: () -> Unit) : GuideSlider(c, "Volume", "volume",
    audio.getStreamMinVolume(MUSIC), audio.getStreamMaxVolume(MUSIC), { audio.getStreamVolume(MUSIC) }, { v ->
        // Android may keep it lower to protect the ears, so the bar always shows what the device says.
        runCatching {
            if (audio.isStreamMute(MUSIC)) mute(audio, false)
            audio.setStreamVolume(MUSIC, v, 0)
        }
    }) {
    private var was = audio.isStreamMute(MUSIC)
    private val news = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            invalidate()
            check()
        }
    }

    /** Not under a finger, because the page is built again. */
    private fun check() {
        val now = audio.isStreamMute(MUSIC)
        if (now == was || held) return
        was = now
        post { if (isAttachedToWindow) muted() }
    }

    override fun released() = check()

    /** Louder first brings back the volume from before the mute. */
    override fun step(by: Int) { if (by > 0 && audio.isStreamMute(MUSIC)) { mute(audio, false); invalidate() } else super.step(by) }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val f = IntentFilter("android.media.VOLUME_CHANGED_ACTION").apply { addAction("android.media.STREAM_MUTE_CHANGED_ACTION") }
        // Only the system may send these.
        if (Build.VERSION.SDK_INT >= 33) context.applicationContext.registerReceiver(news, f, Context.RECEIVER_NOT_EXPORTED)
        else @SuppressLint("UnspecifiedRegisterReceiverFlag") context.applicationContext.registerReceiver(news, f)
    }

    override fun onDetachedFromWindow() {
        runCatching { context.applicationContext.unregisterReceiver(news) }
        super.onDetachedFromWindow()
    }
}

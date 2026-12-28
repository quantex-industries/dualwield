package dev.dualwield.emu

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.View
import java.lang.ref.WeakReference
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread

/** What the Share tab shows. The page is built again after every change, so this lives outside of it. */
private object Share {
    const val MOST = 40
    val ui = Handler(Looper.getMainLooper())
    var guide = WeakReference<GuideBuilder>(null)
    var all: List<Shot>? = null
    var open: Shot? = null
    var sure = false
    private var round = 0

    fun load(a: Activity) {
        val mine = ++round
        val app = a.applicationContext
        thread {
            val found = Capture.list(app)
            ui.post { if (mine == round) { all = found; if (found.none { it.uri == open?.uri }) open = null; guide.get()?.rebuild() } }
        }
    }
}

/**
 * Screenshots and clips. [second]: the picture of a DS game on the lower screen, if there is one, so it is in the
 * screenshot too. [close] closes the guide, because a clip should begin with the game.
 */
fun GuideBuilder.sharePage(a: Activity, second: () -> SurfaceView? = { null }, close: () -> Unit) {
    if (Share.guide.get() !== this) {
        Share.guide = WeakReference(this)
        Share.all = null; Share.open = null; Share.sure = false
        Share.load(a)
    }
    val here = WeakReference(a)
    Capture.changed = { here.get()?.let(Share::load) }

    val shot = Share.open
    if (shot != null) { one(a, shot); return }

    row(MenuItem("Take screenshot", null, "camera") { Capture.screenshot(a, second(), this as? View) })
    if (Capture.recording) row(MenuItem("Stop recording", Capture.time(Capture.elapsed()), "record") { Capture.stop(a); close() })
    else row(MenuItem("Record clip", null, "record") { close(); Capture.record(a) })
    if (!Capture.hasSound(a)) row(MenuItem("Sound in clips", "Off", "sound") { Capture.askSound(a) })

    val all = Share.all
    if (all == null) { note("Looking for your captures…"); return }
    if (all.isEmpty()) { note("Your screenshots and clips will be here, and in your gallery. Hold the menu button for 3 seconds anywhere in DualWield to record a clip."); return }
    heading("Captures")
    tiles(all.take(Share.MOST).map { s -> tile(a, s, false) { Share.open = s; Share.sure = false; restart() } })
    if (all.size > Share.MOST) note("The older ones are in your gallery, in the DualWield albums.")
}

private fun tile(a: Activity, s: Shot, large: Boolean, act: () -> Unit) = GuideTile(
    if (s.video) (if (s.length > 0) Capture.time(s.length) else "Clip") else null,
    "${if (s.video) "Clip" else "Screenshot"}, ${s.title}, ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(s.time))}",
    { v -> Capture.thumb(a, s, large) { v.setImageBitmap(it) } }, act)

private fun GuideBuilder.one(a: Activity, s: Shot) {
    val kind = if (s.video) "clip" else "screenshot"
    if (Share.sure) {
        heading("Delete this $kind?")
        note("It is deleted from the device and can't be brought back.")
        row(MenuItem("Keep it", null, "back") { Share.sure = false; restart() })
        row(MenuItem("Delete", null, "bin") {
            val app = a.applicationContext
            Share.open = null; Share.sure = false
            Share.all = Share.all?.filter { it.uri != s.uri }
            restart()
            thread {
                val gone = Capture.delete(app, s)
                Share.ui.post { if (!gone) Capture.toast(app, "Android did not let DualWield delete it. You can do that in your gallery."); Share.load(a) }
            }
        })
        return
    }
    tiles(listOf(tile(a, s, true) { Capture.view(a, s) }), large = true)
    heading("${s.title} · ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(s.time))}")
    row(MenuItem(if (s.video) "Play" else "View", null, if (s.video) "play" else "picture") { Capture.view(a, s) })
    row(MenuItem("Share", null, "share") { Capture.share(a, s) })
    row(MenuItem("All captures", null, "back") { Share.open = null; restart() })
    row(MenuItem("Delete", null, "bin") { Share.sure = true; restart() })
}

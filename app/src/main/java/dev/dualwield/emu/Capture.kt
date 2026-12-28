package dev.dualwield.emu

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.app.Application
import android.app.Presentation
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Display
import android.view.Gravity
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.max

/** A screenshot or clip made here. [length] in milliseconds, 0 for pictures. */
class Shot(val uri: Uri, val video: Boolean, val name: String, val time: Long, val length: Long) {
    val title get() = name.substringBeforeLast('.').replace(Regex(" \\d{4}-\\d\\d-\\d\\d \\d\\d\\.\\d\\d\\.\\d\\d( \\(\\d+\\))?$"), "")
    val mime get() = if (video) "video/mp4" else "image/png"
}

/**
 * Screenshots, and the part of clip recording that the screens of DualWield see. The recording itself runs in
 * [ClipService], in a process of its own, so a clip can go on from the library into a game. Main thread only,
 * except for [list], [thumb] and [delete].
 */
object Capture {
    private const val ACTION = "dev.dualwield.emu.CLIP_STATE"
    private val ui = Handler(Looper.getMainLooper())

    /** What is being played, for the names of the files. */
    var title: String? = null
        private set
    /** When the clip began, in [System.nanoTime], a moment ahead while it is about to begin. 0: nothing is being recorded. */
    var since = 0L
        private set
    val recording get() = since != 0L
    /** Runs when a recording begins or ends, when a file was saved, and when a screen comes back. */
    var changed: (() -> Unit)? = null
    private var app: Application? = null

    /** Once in onCreate of every screen that can be recorded. Without it a clip does not stop when the user leaves. */
    fun attach(a: Activity, title: String? = null) {
        this.title = title
        if (app != null) return
        app = a.application
        a.application.registerActivityLifecycleCallbacks(watch)
        val f = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= 33) a.application.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") a.application.registerReceiver(receiver, f, "${a.packageName}.NONE", null)
    }

    private var front: Activity? = null
    private val watch = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) {
            front = a
            since = read(a)
            if (recording) send(a, ClipService.HERE) { putExtra("title", title) }
            // After the screen has set up its own window on the lower display.
            ui.postDelayed({ if (front === a) { if (recording) Badge.show(a); changed?.invoke() } }, 400)
        }
        override fun onActivityPaused(a: Activity) {
            if (front !== a) return
            front = null
            HoldButton.cancel()
            Badge.hide()
            if (recording) send(a, ClipService.AWAY) { putExtra("at", System.nanoTime()) }
        }
        override fun onActivityCreated(a: Activity, b: Bundle?) {}
        override fun onActivityStarted(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
        override fun onActivityDestroyed(a: Activity) {}
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val before = recording
            since = i.getLongExtra("since", 0)
            val a = front
            if (a != null && recording != before) {
                Feedback.give(if (recording) Feedback.Kind.OPEN else Feedback.Kind.BACK)
                if (recording) { Badge.show(a); send(a, ClipService.HERE) { putExtra("title", title) } } else Badge.hide()
            }
            changed?.invoke()
        }
    }

    // ------------------------------------------------------------ state between the processes

    private fun state(c: Context) = File(c.noBackupFilesDir, "clip")

    private fun read(c: Context): Long = runCatching {
        val (pid, at) = state(c).readText().split(' ')
        // Left over if the recorder crashed.
        if (File("/proc/$pid/cmdline").readText().trimEnd('\u0000') == "${c.packageName}:clip") at.toLong() else 0L
    }.getOrDefault(0L)

    /** For [ClipService]. */
    internal fun publish(c: Context, since: Long) {
        if (since == 0L) state(c).delete() else state(c).writeText("${android.os.Process.myPid()} $since")
        c.sendBroadcast(Intent(ACTION).setPackage(c.packageName).addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtra("since", since))
    }

    private fun send(c: Context, action: String, more: Intent.() -> Unit = {}) {
        runCatching { c.startService(Intent(c, ClipService::class.java).setAction(action).apply(more)) }
    }

    // ------------------------------------------------------------ clips

    /** Asks for consent, as Android wants it before every recording, and then records. */
    fun record(a: Activity) {
        if (recording) return
        a.startActivity(Intent(a, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION).putExtra("title", title))
    }

    /** [cut]: the clip ends here, in [System.nanoTime]. */
    fun stop(c: Context, cut: Long = System.nanoTime()) { if (recording) send(c, ClipService.STOP) { putExtra("at", cut) } }

    /** The button went down: if this becomes a stop, the ring on the screen must not be in the clip. */
    internal fun press(c: Context, at: Long) { if (recording) send(c, ClipService.PRESS) { putExtra("at", at) } }
    internal fun unpress(c: Context) { if (recording) send(c, ClipService.UNPRESS) }

    fun hasSound(c: Context) = c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == 0
    fun askSound(a: Activity) = a.startActivity(Intent(a, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION).putExtra("sound", true))

    fun time(ms: Long): String {
        val s = max(0, ms) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
    fun elapsed() = (System.nanoTime() - since) / 1_000_000

    // ------------------------------------------------------------ screenshots

    /**
     * A game: only its picture, without anything on top of it. [second] is the part of a DS game on the lower screen.
     * Anywhere else: the window, with [hide] left out.
     */
    fun screenshot(a: Activity, second: SurfaceView? = null, hide: View? = null) {
        val games = listOfNotNull(surface(a.window.decorView), second).filter { it.isShown && it.width > 0 && it.holder.surface.isValid }.distinct()
        if (games.isEmpty()) { window(a, hide); return }
        val got = ArrayList<Bitmap>()
        fun next(i: Int) {
            if (i == games.size) {
                if (got.isEmpty()) failed(a) else thread {
                    // A screen the game does not use stays black.
                    val used = got.filterNot(::isBlack).ifEmpty { got.take(1) }
                    save(a, if (used.size == 1) used[0] else stack(used))
                }
                return
            }
            val r = games[i].holder.surfaceFrame
            val b = Bitmap.createBitmap(max(1, r.width()), max(1, r.height()), Bitmap.Config.ARGB_8888)
            try { PixelCopy.request(games[i], b, { if (it == PixelCopy.SUCCESS) got += b; next(i + 1) }, ui) } catch (e: IllegalArgumentException) { next(i + 1) }
        }
        next(0)
    }

    private fun window(a: Activity, hide: View?) {
        val decor = a.window.decorView
        val v = hide?.takeIf { it.rootView === decor && it.visibility == View.VISIBLE }
        v?.visibility = View.INVISIBLE
        // Two frames later the window is on the screen without it.
        ui.postDelayed({
            val b = Bitmap.createBitmap(max(1, decor.width), max(1, decor.height), Bitmap.Config.ARGB_8888)
            fun end(ok: Boolean) { v?.visibility = View.VISIBLE; if (ok) thread { save(a, b) } else failed(a) }
            try { PixelCopy.request(a.window, b, { end(it == PixelCopy.SUCCESS) }, ui) } catch (e: IllegalArgumentException) { end(false) }
        }, if (v == null) 0 else 90)
    }

    internal fun surface(v: View): SurfaceView? = when {
        v is SurfaceView -> v
        v is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { surface(v.getChildAt(it)) }
        else -> null
    }

    private fun isBlack(b: Bitmap): Boolean {
        for (y in 0 until 24) for (x in 0 until 24)
            if (!dark(b.getPixel((b.width - 1) * x / 23, (b.height - 1) * y / 23))) return false
        return true
    }
    internal fun dark(p: Int) = Color.alpha(p) < 8 || (Color.red(p) < 10 && Color.green(p) < 10 && Color.blue(p) < 10)

    private fun stack(all: List<Bitmap>): Bitmap {
        val out = Bitmap.createBitmap(all.maxOf { it.width }, all.sumOf { it.height }, Bitmap.Config.ARGB_8888)
        val c = Canvas(out).apply { drawColor(Color.BLACK) }
        var y = 0f
        for (b in all) { c.drawBitmap(b, (out.width - b.width) / 2f, y, null); y += b.height }
        return out
    }

    private fun save(c: Context, b: Bitmap) {
        b.setHasAlpha(false)
        val ok = runCatching {
            val uri = insert(c, false, title)
            runCatching {
                c.contentResolver.openOutputStream(uri)!!.use { check(b.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                finish(c, uri, null)
            }.onFailure { c.contentResolver.delete(uri, null, null) }.getOrThrow()
        }.onFailure { Logs.add("Screenshot failed: $it") }.isSuccess
        ui.post { if (ok) { toast(c, "Screenshot saved"); changed?.invoke() } else failed(c) }
    }

    private fun failed(c: Context) = toast(c, "The screenshot could not be saved")
    internal fun toast(c: Context, s: String) = Toast.makeText(c.applicationContext, s, if (s.length > 40) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------ files

    private val PICTURES = "${Environment.DIRECTORY_PICTURES}/DualWield/"
    private val MOVIES = "${Environment.DIRECTORY_MOVIES}/DualWield/"
    private fun table(video: Boolean) = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    internal fun fileName(title: String?, video: Boolean): String {
        val t = (title ?: "DualWield").replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex(" +"), " ").trim().trimStart('.').take(60).trim().ifEmpty { "DualWield" }
        return "$t ${SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date())}.${if (video) "mp4" else "png"}"
    }

    /** A new file that other apps can not see before [finish]. */
    internal fun insert(c: Context, video: Boolean, title: String?): Uri = checkNotNull(c.contentResolver.insert(table(video), ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName(title, video))
        put(MediaStore.MediaColumns.MIME_TYPE, if (video) "video/mp4" else "image/png")
        put(MediaStore.MediaColumns.RELATIVE_PATH, if (video) MOVIES else PICTURES)
        put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis())
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    })) { "Android did not make a file." }

    internal fun finish(c: Context, uri: Uri, name: String?) {
        fun done(more: ContentValues.() -> Unit) = c.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0); more() }, null, null) > 0
        // The new name is not worth losing the file for.
        if (name != null && runCatching { done { put(MediaStore.MediaColumns.DISPLAY_NAME, name) } }.getOrDefault(false)) return
        check(done {}) { "Android did not publish the file." }
    }

    /** Newest first. */
    fun list(c: Context): List<Shot> = listOf(false, true).flatMap { video ->
        val out = ArrayList<Shot>()
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_ADDED) +
            if (video) arrayOf(MediaStore.MediaColumns.DURATION) else emptyArray()
        runCatching {
            c.contentResolver.query(table(video), columns, "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(if (video) MOVIES else PICTURES), null)?.use { q ->
                while (q.moveToNext()) out += Shot(ContentUris.withAppendedId(table(video), q.getLong(0)), video, q.getString(1) ?: "", q.getLong(2) * 1000, if (video) q.getLong(3) else 0)
            }
        }.onFailure { Logs.add("Captures could not be listed: $it") }
        out
    }.sortedByDescending { it.time }

    fun delete(c: Context, s: Shot): Boolean = runCatching { c.contentResolver.delete(s.uri, null, null) > 0 }.getOrDefault(false)

    private val thumbs = object : LruCache<String, Bitmap>(24 shl 20) { override fun sizeOf(k: String, b: Bitmap) = b.byteCount }
    private val loader = Executors.newSingleThreadExecutor()

    /** Calls [done] on the main thread, at once if the picture is known. */
    fun thumb(c: Context, s: Shot, large: Boolean, done: (Bitmap) -> Unit) {
        val key = "${s.uri}$large"
        thumbs.get(key)?.let { done(it); return }
        val app = c.applicationContext
        loader.execute {
            val b = runCatching { app.contentResolver.loadThumbnail(s.uri, if (large) Size(960, 540) else Size(480, 270), null) }.getOrNull() ?: return@execute
            thumbs.put(key, b)
            ui.post { done(b) }
        }
    }

    private fun open(a: Activity, i: Intent) {
        runCatching { a.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION), ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()) }
            .onFailure { toast(a, "No app on this device can open it") }
    }
    fun view(a: Activity, s: Shot) = open(a, Intent(Intent.ACTION_VIEW).setDataAndType(s.uri, s.mime))
    fun share(a: Activity, s: Shot) {
        val send = Intent(Intent.ACTION_SEND).setType(s.mime).putExtra(Intent.EXTRA_STREAM, s.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(s.title, s.uri)
        open(a, Intent.createChooser(send, if (s.video) "Share clip" else "Share screenshot"))
    }

    // ------------------------------------------------------------ the red dot

    /**
     * The red dot with the time. With two screens it is on the lower one, which is not recorded. With one screen Android
     * gives apps no way to hide something from a recording: a secure window only turns black there. So the dot shows
     * just before the clip begins, and after that only where the screen is black anyway, like the bars beside a game.
     */
    private object Badge {
        private var dot: Dot? = null
        private var host: Activity? = null
        private var below: Presentation? = null
        private var black = 0

        fun show(a: Activity) {
            if (host === a) return
            hide()
            val mine = @Suppress("DEPRECATION") a.windowManager.defaultDisplay.displayId
            val other = a.getSystemService(DisplayManager::class.java).getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull { it.displayId != mine }
            host = a
            if (other != null) below = runCatching { Presentation(a, other).apply {
                val v = Dot(context)
                dot = v
                window!!.apply {
                    addFlags(FLAGS)
                    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    setGravity(Gravity.TOP or Gravity.END)
                    decorView.setPadding(0, 0, 0, 0)
                }
                setCancelable(false)
                setContentView(v, ViewGroup.LayoutParams(v.wide, v.high))
                window!!.setLayout(v.wide, v.high)
                show()
            } }.getOrNull()
            if (below == null) {
                val v = Dot(a)
                dot = v
                val p = WindowManager.LayoutParams(v.wide, v.high, WindowManager.LayoutParams.TYPE_APPLICATION, FLAGS or WindowManager.LayoutParams.FLAG_SECURE, PixelFormat.TRANSLUCENT).apply {
                    gravity = Gravity.TOP or Gravity.RIGHT
                    x = a.dp(22); y = a.dp(12) + top(a)
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                black = 0
                if (elapsed() > 0) v.visibility = View.INVISIBLE
                if (runCatching { a.windowManager.addView(v, p) }.isFailure) { hide(); return }
                // Off the screen before the first picture is taken.
                if (elapsed() < 0) v.postDelayed({ if (dot === v) v.visibility = View.INVISIBLE }, max(0, -elapsed() - 200))
                ui.postDelayed(look, max(0, -elapsed()) + 500)
            }
            ui.post(tick)
        }

        fun hide() {
            ui.removeCallbacks(tick)
            ui.removeCallbacks(look)
            val a = host; val v = dot
            runCatching { below?.dismiss() }
            if (below == null && a != null && v != null) runCatching { a.windowManager.removeViewImmediate(v) }
            below = null; dot = null; host = null
        }

        private val tick = object : Runnable { override fun run() { dot?.invalidate(); ui.postDelayed(this, 1000) } }

        @Suppress("DEPRECATION") private fun top(a: Activity) = a.window.decorView.rootWindowInsets?.systemWindowInsetTop ?: 0

        private val look = object : Runnable {
            override fun run() {
                val a = host ?: return; val v = dot ?: return
                val decor = a.window.decorView
                val x = decor.width - a.dp(22) - v.wide; val y = a.dp(12) + top(a)
                val m = a.dp(3)
                isDark(a, Rect(x - m, max(0, y - m), x + v.wide + m, y + v.high + m)) { ok ->
                    if (dot !== v) return@isDark
                    black = if (ok) black + 1 else 0
                    val to = if (black >= 3) View.VISIBLE else View.INVISIBLE
                    if (v.visibility != to) v.visibility = to
                }
                ui.postDelayed(this, 1000)
            }
        }

        /** Reads a few points of this part of the window, and of the game below it. */
        private fun isDark(a: Activity, r: Rect, done: (Boolean) -> Unit) {
            fun read(b: Bitmap): Boolean { for (y in 0 until b.height) for (x in 0 until b.width) if (!dark(b.getPixel(x, y))) return false; return true }
            val b = Bitmap.createBitmap(24, 10, Bitmap.Config.ARGB_8888)
            val v = surface(a.window.decorView)?.takeIf { it.isShown && it.holder.surface.isValid }
            try {
                PixelCopy.request(a.window, r, b, { w ->
                    if (w != PixelCopy.SUCCESS || !read(b)) { done(false); return@request }
                    if (v == null) { done(true); return@request }
                    val at = IntArray(2).also(v::getLocationInWindow)
                    val part = Rect(r).apply { offset(-at[0], -at[1]) }
                    // Beside the game there is only the black window.
                    if (!part.intersect(0, 0, v.width, v.height)) { done(true); return@request }
                    b.eraseColor(0)
                    try { PixelCopy.request(v, part, b, { done(it == PixelCopy.SUCCESS && read(b)) }, ui) } catch (e: IllegalArgumentException) { done(false) }
                }, ui)
            } catch (e: IllegalArgumentException) { done(false) }
        }

        private const val FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
    }

    @SuppressLint("ViewConstructor")
    private class Dot(c: Context) : View(c) {
        private val d = resources.displayMetrics.density
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK_MUTED; textSize = 12 * d; typeface = Type.of(c, 600); fontFeatureSettings = "tnum" }
        private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
        private val red = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF3B30.toInt() }
        val wide = c.dp(58)
        val high = c.dp(22)
        init { contentDescription = "Recording a clip" }
        override fun onDraw(c: Canvas) {
            c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), height / 2f, height / 2f, back)
            c.drawCircle(11 * d, height / 2f, 4 * d, red)
            c.drawText(time(elapsed()), 20 * d, height / 2f - (text.ascent() + text.descent()) / 2, text)
        }
    }
}

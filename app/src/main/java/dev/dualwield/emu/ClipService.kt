package dev.dualwield.emu

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Records the main screen and the sound of DualWield. Android draws the screen straight into the hardware encoder, so
 * the app copies no pictures, and nothing is encoded unless a clip is being made. It has a process of its own: the clip
 * goes on when the library closes and a game starts, and nothing here can hold up a game.
 *
 * The encoded data stays in memory for a moment when the user leaves or holds the button, because only later it is
 * known whether the clip ends there. All of this runs on the main thread, apart from the encoders.
 */
class ClipService : Service() {
    companion object {
        const val START = "start"; const val STOP = "stop"; const val HERE = "here"; const val AWAY = "away"
        const val PRESS = "press"; const val UNPRESS = "unpress"
        internal const val TAG = "DualWieldClip"
        private const val NOTE = 7
        private const val CHANNEL = "clips"
        /** Time for the screen to go back to the game, and for the red dot to be seen. */
        private const val LEAD = 1200L
        /** A game may take this long to appear after the library is gone. */
        private const val GRACE = 8000L
        private const val MAX_LENGTH = 10 * 60_000L
        private const val ROOM_START = 700L shl 20
        private const val ROOM_MIN = 300L shl 20
    }

    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        // What a crash left unfinished can not be played.
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            contentResolver.delete(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 1")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(packageName))
            })
        }
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val s = session
        val at = i?.getLongExtra("at", System.nanoTime()) ?: 0
        when (i?.action) {
            START -> begin(i)
            STOP -> s?.end(at, null)
            HERE -> s?.here(i.getStringExtra("title"))
            AWAY -> s?.away(at)
            PRESS -> s?.press(at)
            UNPRESS -> s?.press(Long.MAX_VALUE)
        }
        if (session == null) stopSelf(id)
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun begin(i: Intent) {
        // Android wants the notification first, and only then hands out the screen.
        val shown = runCatching { startForeground(NOTE, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) }
        if (session != null) return
        val s = Session(i.getStringExtra("title"))
        session = s
        runCatching {
            shown.getOrThrow()
            if (room() < ROOM_START) throw Told("There is not enough free space for a clip.")
            s.open(i.getIntExtra("result", 0), i.getParcelableExtra("data")!!)
        }.onFailure { s.fail(it) }
    }

    /** An error with a text for the user. */
    private class Told(message: String) : Exception(message)

    private fun note(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Clips", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, ClipService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_clip).setContentTitle("Recording a clip").setOngoing(true)
            .setUsesChronometer(true).setWhen(System.currentTimeMillis() + LEAD).setShowWhen(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_clip), "Stop", stop).build()).build()
    }

    private fun room() = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(Long.MAX_VALUE)

    /** Whether a screen of DualWield is in front, whatever its process has told. */
    private fun inFront() = runCatching {
        getSystemService(ActivityManager::class.java).runningAppProcesses.any { it.pid != Process.myPid() && it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND }
    }.getOrDefault(true)

    override fun onDestroy() { session?.end(System.nanoTime(), null); super.onDestroy() }

    // ------------------------------------------------------------ one recording

    private inner class Session(private var title: String?) {
        private var projection: MediaProjection? = null
        private var screen: VirtualDisplay? = null
        private var sound: AudioRecord? = null
        private var silent: String? = null
        private var take: Take? = null
        private var parts = 0
        private var began = 0L
        private var ended = false
        private var seen = System.nanoTime()
        private var left = Long.MAX_VALUE
        private var guessed = false
        private var pressed = Long.MAX_VALUE
        private val displays = getSystemService(DisplayManager::class.java)

        fun open(result: Int, data: Intent) {
            val p = checkNotNull(getSystemService(MediaProjectionManager::class.java).getMediaProjection(result, data))
            projection = p
            // Android ends it when the screen is locked, or when the user stops it in the status bar.
            p.registerCallback(object : MediaProjection.Callback() { override fun onStop() = end(System.nanoTime(), null) }, main)
            if (!Capture.hasSound(this@ClipService)) silent = "without sound, because the microphone permission is off"
            else {
                sound = runCatching { listen(p) }.onFailure { Log.w(TAG, "No sound", it) }.getOrNull()
                if (sound == null) silent = "without sound, because Android did not allow recording it"
            }
            silent?.let { Capture.toast(this@ClipService, "Recording $it") }
            val lead = if (silent == null) LEAD else 3 * LEAD
            began = System.nanoTime() + lead * 1_000_000
            Capture.publish(this@ClipService, began)
            main.postDelayed(roll, lead)
        }

        /** Only the sound of DualWield itself, before the volume control. The microphone is not involved. */
        @SuppressLint("MissingPermission")
        private fun listen(p: MediaProjection): AudioRecord {
            val what = AudioPlaybackCaptureConfiguration.Builder(p).addMatchingUid(Process.myUid())
                .addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(Take.RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val r = AudioRecord.Builder().setAudioPlaybackCaptureConfig(what).setAudioFormat(format)
                .setBufferSizeInBytes(max(Take.RATE * 4 / 4, 2 * AudioRecord.getMinBufferSize(Take.RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT))).build()
            try {
                r.startRecording()
                check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "It did not start" }
            } catch (e: Exception) { r.release(); throw e }
            return r
        }

        private val roll = Runnable {
            runCatching {
                val m = size()
                val t = Take(this@ClipService, m.widthPixels, m.heightPixels, sound, title) { main.post { end(System.nanoTime(), "The encoder of this device failed.") } }
                take = t
                parts++
                limit()
                screen = projection!!.createVirtualDisplay("DualWield clip", t.width, t.height, m.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, t.surface, null, null)
                displays.registerDisplayListener(turn, main)
                main.postDelayed(watch, 1000)
            }.onFailure(::fail)
        }

        @Suppress("DEPRECATION")
        private fun size() = DisplayMetrics().also { displays.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it) }

        /** A video has one shape, so a phone that is turned begins a new file. */
        private val turn = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) {}
            override fun onDisplayChanged(id: Int) {
                if (id != Display.DEFAULT_DISPLAY) return
                main.removeCallbacks(again)
                main.postDelayed(again, 250)
            }
        }
        private val again = Runnable {
            val old = take
            val m = size()
            if (ended || old == null || (m.widthPixels > m.heightPixels) == (old.width > old.height)) return@Runnable
            runCatching {
                screen!!.surface = null
                old.finish(min(System.nanoTime(), min(left, pressed)), title)
                val t = Take(this@ClipService, m.widthPixels, m.heightPixels, sound, title) { main.post { end(System.nanoTime(), "The encoder of this device failed.") } }
                take = t
                parts++
                limit()
                screen!!.resize(t.width, t.height, m.densityDpi)
                screen!!.surface = t.surface
            }.onFailure(::fail)
        }

        private val watch = object : Runnable {
            override fun run() {
                if (ended) return
                val now = System.nanoTime()
                // Normally the screens say so themselves, but not if a game crashes.
                if (inFront()) { seen = now; if (guessed) here(null) } else if (left == Long.MAX_VALUE) { away(seen); guessed = true }
                if (now - began > MAX_LENGTH * 1_000_000) end(now, "Clips can be 10 minutes long.")
                else if (room() < ROOM_MIN) end(now, "The storage is almost full.")
                else main.postDelayed(this, 1000)
            }
        }

        fun here(name: String?) {
            if (title == null) title = name
            left = Long.MAX_VALUE; guessed = false
            main.removeCallbacks(gone)
            limit()
        }

        fun away(at: Long) {
            left = at
            main.removeCallbacks(gone)
            main.postDelayed(gone, GRACE)
            limit()
        }
        private val gone = Runnable { end(left, "It ended when you left DualWield.") }

        fun press(at: Long) {
            pressed = at
            main.removeCallbacks(released)
            if (at != Long.MAX_VALUE) main.postDelayed(released, 6000)
            limit()
        }
        private val released = Runnable { press(Long.MAX_VALUE) }

        private fun limit() { take?.limit(min(left, pressed)) }

        fun fail(e: Throwable) {
            Log.w(TAG, "Clip failed", e)
            end(System.nanoTime(), (e as? Told)?.message ?: "The recording did not work on this device.")
        }

        /** [why]: something the user did not do. */
        fun end(at: Long, why: String?) {
            if (ended) return
            ended = true
            for (r in listOf(roll, again, watch, gone, released)) main.removeCallbacks(r)
            displays.unregisterDisplayListener(turn)
            Capture.publish(this@ClipService, 0)
            val t = take
            runCatching { screen?.surface = null }
            val error = runCatching { t?.finish(min(at, left), title) }.onFailure { Log.w(TAG, "Not saved", it) }.exceptionOrNull()
            runCatching { screen?.release() }
            runCatching { projection?.stop() }
            runCatching { sound?.release() }
            val saved = parts > 1 || t?.saved == true
            val text = when {
                error != null && !saved -> "The clip could not be saved."
                !saved -> if (t == null) why ?: "No clip was recorded." else "The clip was too short."
                parts > 1 -> "Clips saved"
                silent == null && t?.heard == false -> "Clip saved, but Android gave it no sound"
                else -> "Clip saved"
            }
            if (saved) Notices.clip(this@ClipService, title ?: "DualWield", System.currentTimeMillis().toString())
            Capture.toast(this@ClipService, if (saved && why != null) "$text. $why" else text)
            Capture.publish(this@ClipService, 0)  // the file is there now
            session = null
            @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
        }
    }
}

/** One file: the encoders, what they made that is not written yet, and the file. */
private class Take(private val c: Context, w: Int, h: Int, private val record: AudioRecord?, title: String?, private val failed: () -> Unit) {
    companion object { const val RATE = 48000 }

    private class Sample(val video: Boolean, val data: ByteBuffer, val at: Long, val flags: Int)

    private val worker = HandlerThread("clip").apply { start() }
    private val codec: MediaCodec
    val surface: Surface
    var width = 0; private set
    var height = 0; private set

    private val uri = Capture.insert(c, true, title)
    private val file = c.contentResolver.openFileDescriptor(uri, "rw")!!
    private val muxer = MediaMuxer(file.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val lock = Any()
    private val waiting = ArrayDeque<Sample>()
    private var picture: MediaFormat? = null
    private var sound: MediaFormat? = null
    private var needSound = record != null
    private var tracks = IntArray(2) { -1 }
    private var running = false
    private var closed = false
    private var limit = Long.MAX_VALUE
    private val opened = System.nanoTime() / 1000
    private var zero = -1L
    private val last = longArrayOf(-1, -1)
    private val finished = CountDownLatch(1)
    @Volatile private var listening = record != null
    var saved = false; private set
    /** Whether there was any sound that is not silence. */
    @Volatile var heard = record == null; private set

    init {
        val made = runCatching { encoder(w, h) }.onFailure { drop() }.getOrThrow()
        codec = made.first
        surface = made.second
    }
    private val ears = if (record == null) null else thread(name = "clip sound") { runCatching { hear(record!!) }.onFailure { Log.w(ClipService.TAG, "Sound stopped", it) }; synchronized(lock) { needSound = false } }

    /** H.264 in hardware, 1080p60 at most, and less if the device can not do that. */
    private fun encoder(w: Int, h: Int): Pair<MediaCodec, Surface> {
        val type = MediaFormat.MIMETYPE_VIDEO_AVC
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && type in it.supportedTypes }
        var error: Throwable? = null
        for (info in all.sortedByDescending { it.isHardwareAccelerated }) {
            val can = info.getCapabilitiesForType(type).videoCapabilities
            for (short in if (info.isHardwareAccelerated) listOf(1080, 720) else listOf(720)) {
                val k = min(1f, min(short / min(w, h).toFloat(), short * 16 / 9f / max(w, h)))
                val a = max(2, can.widthAlignment); val b = max(2, can.heightAlignment)
                val x = (w * k / a + 0.5f).toInt() * a; val y = (h * k / b + 0.5f).toInt() * b
                if (!can.isSizeSupported(x, y)) continue
                val fps = min(if (info.isHardwareAccelerated) 60 else 30, can.getSupportedFrameRatesFor(x, y).upper.toInt())
                for (high in listOf(true, false)) {
                    var m: MediaCodec? = null
                    try {
                        val f = MediaFormat.createVideoFormat(type, x, y).apply {
                            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                            setInteger(MediaFormat.KEY_BIT_RATE, can.bitrateRange.clamp((x * y * fps * 0.13f).toInt()))
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                            // Screens with 120 Hz would otherwise double the work.
                            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                            // A still picture, as in a menu, sends no frames of its own.
                            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                            if (high) setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        }
                        m = MediaCodec.createByCodecName(info.name)
                        m.setCallback(output, Handler(worker.looper))
                        m.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        val s = m.createInputSurface()
                        m.start()
                        width = x; height = y
                        Log.i(ClipService.TAG, "${info.name}: ${x}x$y at $fps")
                        return m to s
                    } catch (e: Exception) { error = e; runCatching { m?.release() } }
                }
            }
        }
        throw error ?: IllegalStateException("No H.264 encoder")
    }

    private val output get() = object : MediaCodec.Callback() {
        private var shift = Long.MIN_VALUE
        override fun onInputBufferAvailable(m: MediaCodec, i: Int) {}
        override fun onOutputFormatChanged(m: MediaCodec, f: MediaFormat) = synchronized(lock) { picture = f; write() }
        override fun onError(m: MediaCodec, e: MediaCodec.CodecException) { Log.w(ClipService.TAG, "Encoder", e); finished.countDown(); failed() }
        override fun onOutputBufferAvailable(m: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
            runCatching {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val now = System.nanoTime() / 1000
                    // Pictures should carry the same clock as everything else here.
                    if (shift == Long.MIN_VALUE) shift = if (abs(now - info.presentationTimeUs) > 3_000_000) now - info.presentationTimeUs else 0
                    add(true, m.getOutputBuffer(i)!!, info, info.presentationTimeUs + shift)
                }
                m.releaseOutputBuffer(i, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) finished.countDown()
        }
    }

    private fun add(video: Boolean, from: ByteBuffer, info: MediaCodec.BufferInfo, at: Long) {
        from.position(info.offset).limit(info.offset + info.size)
        val copy = ByteBuffer.allocate(info.size).put(from).apply { flip() }
        synchronized(lock) {
            if (closed) return
            waiting.addLast(Sample(video, copy, at, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME))
            write()
        }
    }

    /** Nothing after this moment goes into the file for now. */
    fun limit(nano: Long) = synchronized(lock) { limit = if (nano == Long.MAX_VALUE) nano else nano / 1000; write() }

    /** With [lock]. */
    private fun write() {
        if (closed) return
        if (!running) {
            val p = picture ?: return
            // The sound should be there within moments. If not, the clip goes on without it.
            if (sound == null && needSound && System.nanoTime() / 1000 - opened < 2_000_000) return
            tracks[0] = muxer.addTrack(p)
            sound?.let { tracks[1] = muxer.addTrack(it) }
            muxer.start()
            running = true
        }
        val info = MediaCodec.BufferInfo()
        while (waiting.isNotEmpty() && waiting.first().at <= limit) {
            val s = waiting.removeFirst()
            val k = if (s.video) 0 else 1
            if (zero < 0) { if (s.video && s.flags != 0) zero = s.at else continue }
            val at = s.at - zero
            if (tracks[k] < 0 || at <= last[k]) continue
            last[k] = at
            info.set(0, s.data.limit(), at, s.flags)
            try { muxer.writeSampleData(tracks[k], s.data, info) } catch (e: Exception) { Log.w(ClipService.TAG, "Write", e); closed = true; failed(); return }
        }
    }

    /** Sound in, AAC out, on a thread of its own. */
    private fun hear(r: AudioRecord) {
        val aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            aac.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aac.start()
            val pcm = ByteArray(1024 * 4)
            val info = MediaCodec.BufferInfo()
            var next = -1L
            // What piled up since the last file is older than this one.
            while (r.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING) > 0) if (!listening) return
            while (listening) {
                val n = r.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (n < 0) { Log.w(ClipService.TAG, "Sound read $n"); break }
                if (n == 0) { Thread.sleep(5); continue }
                if (!heard && (0 until n).any { pcm[it].toInt() != 0 }) heard = true
                val length = n / 4 * 1_000_000L / RATE
                val at = System.nanoTime() / 1000 - length
                // One block follows the other, unless there was a gap.
                if (next < 0 || at - next > 80_000) next = at
                val i = aac.dequeueInputBuffer(20_000)
                if (i >= 0) {
                    aac.getInputBuffer(i)!!.apply { clear(); put(pcm, 0, n) }
                    aac.queueInputBuffer(i, 0, n, next, 0)
                }
                next += length
                while (true) {
                    val o = aac.dequeueOutputBuffer(info, 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { synchronized(lock) { if (!running) sound = aac.outputFormat; write() }; continue }
                    if (o < 0) break
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) add(false, aac.getOutputBuffer(o)!!, info, info.presentationTimeUs)
                    aac.releaseOutputBuffer(o, false)
                }
            }
        } finally { runCatching { aac.stop() }; aac.release() }
    }

    /** Ends the file at [cut], and throws it away if nothing is left. */
    fun finish(cut: Long, title: String?) {
        listening = false
        ears?.join(500)
        runCatching { codec.signalEndOfInputStream(); finished.await(1500, TimeUnit.MILLISECONDS) }
        runCatching { codec.stop() }
        codec.release()
        surface.release()
        worker.quitSafely()
        val ok = synchronized(lock) {
            needSound = false
            limit = cut / 1000
            runCatching { write() }
            waiting.clear()
            closed = true
            running && last[0] >= 700_000 && runCatching { muxer.stop() }.isSuccess
        }
        runCatching { muxer.release() }
        file.close()
        if (!ok) { c.contentResolver.delete(uri, null, null); return }
        Capture.finish(c, uri, Capture.fileName(title, true))
        saved = true
    }

    private fun drop() {
        worker.quitSafely()
        runCatching { muxer.release() }
        runCatching { file.close() }
        runCatching { c.contentResolver.delete(uri, null, null) }
    }
}

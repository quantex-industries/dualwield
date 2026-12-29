package dev.dualwield.emu

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min

/**
 * Profile pictures: always 128 x 128 pixels of 16 bits without a file format, in the folder of the network service. So
 * a picture from a friend is never given to an image decoder.
 */
object Pfp {
    const val SIZE = 128
    private const val BYTES = SIZE * SIZE * 2
    private val cache = ConcurrentHashMap<String, Pair<Any, Bitmap>>()

    private fun dir(c: Context) = File(c.filesDir, "net")
    private fun own(c: Context) = File(dir(c), "avatar.rgb")

    fun mine(c: Context): Bitmap? = own(c).let { read(it, it.lastModified()) }

    /** [stamp] changes with the picture. */
    fun of(c: Context, id: String, stamp: String): Bitmap? = read(File(dir(c), "avatars/$id.rgb"), stamp)

    private fun read(f: File, stamp: Any): Bitmap? {
        cache[f.path]?.let { if (it.first == stamp) return it.second }
        if (f.length() != BYTES.toLong()) { cache.remove(f.path); return null }
        val b = runCatching { Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.RGB_565).apply { copyPixelsFromBuffer(ByteBuffer.wrap(f.readBytes())) } }.getOrNull() ?: return null
        cache[f.path] = stamp to b
        return b
    }

    fun clear(c: Context) { own(c).delete() }

    /** Takes the middle of the picture. Not on the main thread. */
    fun take(c: Context, u: Uri) {
        val whole = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, u)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val k = min(info.size.width, info.size.height) / (SIZE * 2)
            if (k > 1) d.setTargetSampleSize(k)
        }
        val side = min(whole.width, whole.height)
        val x = (whole.width - side) / 2; val y = (whole.height - side) / 2
        val small = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        Canvas(small).apply {
            drawColor(0xFF1A1C20.toInt())
            drawBitmap(whole, Rect(x, y, x + side, y + side), Rect(0, 0, SIZE, SIZE), Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
        }
        // Drawing into 16 bits with dithering, so there are no visible steps in smooth areas.
        val flat = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.RGB_565)
        Canvas(flat).drawBitmap(small, 0f, 0f, Paint(Paint.DITHER_FLAG))
        val bytes = ByteBuffer.allocate(BYTES)
        flat.copyPixelsToBuffer(bytes)
        dir(c).mkdirs()
        val part = File(dir(c), "avatar.part")
        part.writeBytes(bytes.array())
        if (!part.renameTo(own(c))) error("not saved")
    }
}

/** A picture cut to a circle. [ring] is the colour of a thin line around it. */
internal class RoundPicture(b: Bitmap, private val ring: Int = 0) : Drawable() {
    private val w = b.width.toFloat()
    private val shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = this@RoundPicture.shader }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = ring }

    override fun onBoundsChange(r: Rect) = shader.setLocalMatrix(Matrix().apply { setScale(r.width() / w, r.height() / w); postTranslate(r.left.toFloat(), r.top.toFloat()) })

    override fun draw(c: Canvas) {
        val r = min(bounds.width(), bounds.height()) / 2f
        c.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), r, paint)
        if (ring == 0) return
        line.strokeWidth = max(1f, r / 9)
        c.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), r - line.strokeWidth / 2, line)
    }

    override fun setAlpha(a: Int) { paint.alpha = a }
    override fun setColorFilter(f: ColorFilter?) { paint.colorFilter = f }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Android's own picker, so DualWield sees only the one picture that is chosen. Nothing of this activity is visible. */
class PfpActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        NetHub.open(this)
        if (state != null) return
        val photo = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*") else null
        val file = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        if (listOfNotNull(photo, file).none { runCatching { startActivityForResult(it, 1) }.isSuccess }) {
            Toast.makeText(this, "This device has no app to choose a picture", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val u = data?.data?.takeIf { result == RESULT_OK }
        if (u == null) { finish(); return }
        thread {
            val ok = runCatching { Pfp.take(applicationContext, u) }.onFailure { Logs.add("Profile picture: $it") }.isSuccess
            runOnUiThread {
                if (ok) NetHub.command("avatar") else Toast.makeText(this, "This picture can't be read", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    override fun onDestroy() { NetHub.close(); super.onDestroy() }
}

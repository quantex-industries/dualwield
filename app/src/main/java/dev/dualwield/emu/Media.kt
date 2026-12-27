package dev.dualwield.emu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import kotlin.math.max

/** What is known about a game. [rating] is 0 to 5. */
class GameInfo(
    val title: String?, val about: String?, val rating: Float?, val year: String?,
    val developer: String?, val publisher: String?, val genre: String?, val players: String?,
)

/** Everything the lower screen shows about a game besides its cover. */
class GameDetails(val info: GameInfo?, val logo: Bitmap?, val hero: Bitmap?)

/**
 * Finds artwork and texts that iiSU, ES-DE or the user already put on the device. Nothing is downloaded.
 * iiSU: Android/media/com.iisulauncher/iiSULauncher/assets/media/roms/consoles/<console>/<file name>/ with icon, title,
 * hero_N and slide_N. iiSU keeps texts it scraped itself in private storage, so those come from the ES-DE lists it links to.
 * Everything here reads storage: call it off the main thread.
 */
object Media {
    private class Places(val iisu: List<File>, val lists: List<File>, val media: List<File>)
    @Volatile private var places: Places? = null

    private fun places(c: Context): Places = places ?: synchronized(this) {
        places ?: run {
            val volumes = Store.volumes(c)
            val es = volumes.flatMap { v ->
                v.walkTopDown().maxDepth(3).onEnter { it.name != "Android" && !it.name.startsWith(".") }
                    .filter { it.isDirectory && File(it, "gamelists").isDirectory }.toList()
            }
            val chosen = es.mapNotNull { e ->
                runCatching { Regex("name=\"MediaDirectory\"\\s+value=\"([^\"]+)\"").find(File(e, "settings/es_settings.xml").readText())?.groupValues?.get(1) }
                    .getOrNull()?.let(::File)
            }
            Places(Iisu.homes(c).map { File(it, "assets/media/roms/consoles") }.filter { it.isDirectory },
                es.map { File(it, "gamelists") }, (chosen + es.map { File(it, "downloaded_media") }).filter { it.isDirectory })
        }.also { places = it }
    }

    /** Looks again next time, for example after the user scraped new games. */
    fun forget() { places = null; known.evictAll() }

    private val known = LruCache<String, GameDetails>(12)

    fun details(c: Context, g: Store.Game): GameDetails = known.get(g.file.path)
        ?: GameDetails(info(c, g), logo(c, g)?.let { decode(it, 700) }, hero(c, g)?.let { decode(it, 1000) }).also { known.put(g.file.path, it) }

    /** Decodes at roughly [size] pixels, because scraped pictures can be huge. */
    private fun decode(f: File, size: Int): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        o.inSampleSize = max(1, max(o.outWidth, o.outHeight) / size)
        o.inJustDecodeBounds = false
        BitmapFactory.decodeFile(f.path, o)
    }.getOrNull()

    /** The console folder the game is in, then the other names in use for that console. */
    private fun consoles(g: Store.Game): List<String> =
        (generateSequence(g.file.parentFile) { it.parentFile }.take(4).firstOrNull { Sys.byId(it.name) != null }?.let { listOf(it.name) }.orEmpty() +
            g.system.id + g.system.folders).distinct()

    private fun picture(dir: File, name: String) = listOf("png", "jpg", "jpeg", "webp").map { File(dir, "$name.$it") }.firstOrNull { it.isFile }

    private fun iisu(c: Context, g: Store.Game, name: String): File? = places(c).iisu.firstNotNullOfOrNull { root ->
        consoles(g).firstNotNullOfOrNull { picture(File(root, "$it/${g.file.nameWithoutExtension}"), name) }
    }

    private fun esde(c: Context, g: Store.Game, kind: String): File? = places(c).media.firstNotNullOfOrNull { root ->
        consoles(g).firstNotNullOfOrNull { picture(File(root, "$it/$kind"), g.file.nameWithoutExtension) }
    }

    private fun own(g: Store.Game): File? = listOf(File(Store.root, "covers/${g.system.id}"), File(g.file.parentFile, "covers"), g.file.parentFile!!)
        .firstNotNullOfOrNull { picture(it, g.file.nameWithoutExtension) }

    fun square(c: Context, g: Store.Game) = own(g) ?: iisu(c, g, "icon") ?: esde(c, g, "covers")
    fun portrait(c: Context, g: Store.Game) = own(g) ?: esde(c, g, "covers") ?: iisu(c, g, "icon")
    fun logo(c: Context, g: Store.Game) = iisu(c, g, "title") ?: esde(c, g, "marquees")

    /** A wide picture: iiSU's hero or slide, otherwise ES-DE's fan art or screenshot. */
    fun hero(c: Context, g: Store.Game) = listOf("hero_1", "hero_0", "hero", "slide_1", "slide_0", "slide").firstNotNullOfOrNull { iisu(c, g, it) }
        ?: esde(c, g, "fanart") ?: esde(c, g, "screenshots")

    /** Reads ES-DE's lists, and a gamelist.xml that other scrapers leave in the ROM folder. */
    fun info(c: Context, g: Store.Game): GameInfo? {
        val lists = places(c).lists.flatMap { l -> consoles(g).map { File(l, "$it/gamelist.xml") } } +
            generateSequence(g.file.parentFile) { it.parentFile }.take(3).map { File(it, "gamelist.xml") }
        return lists.filter { it.isFile }.firstNotNullOfOrNull { f -> runCatching { find(f, g.file.name) }.getOrNull() }
    }

    private fun find(list: File, name: String): GameInfo? = list.inputStream().buffered().use { input ->
        val x = Xml.newPullParser().apply { setInput(input, null) }
        var fields: HashMap<String, String>? = null
        while (true) {
            when (x.next()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.START_TAG -> if (x.name == "game") fields = HashMap()
                    else if (fields != null) { val tag = x.name; fields[tag] = x.nextText().trim() }
                XmlPullParser.END_TAG -> if (x.name == "game") {
                    val f = fields.orEmpty()
                    if (f["path"]?.substringAfterLast('/') == name) {
                        fun text(k: String) = f[k]?.takeIf { it.isNotEmpty() && !it.equals("unknown", true) }
                        return GameInfo(text("name"), text("desc"), f["rating"]?.toFloatOrNull()?.takeIf { it > 0 }?.let { (it * 5).coerceAtMost(5f) },
                            f["releasedate"]?.take(4)?.takeIf { it.length == 4 && it > "1970" }, text("developer"), text("publisher"), text("genre"), text("players"))
                    }
                    fields = null
                }
            }
        }
        null
    }
}

package dev.dualwield.emu

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** SHA-256 of game files, to find out whether two people have the same one. Off the main thread: a large game takes a while. */
object GameHash {
    /** Files up to this size are compared even if their name is different. */
    private const val SMALL = 256L shl 20

    /** Systems whose games can be played together. The others say that they can not. */
    val TOGETHER = setOf(Sys.NDS, Sys.GBA, Sys.N64, Sys.SWITCH, Sys.SWITCH2, Sys.XBOX)

    private fun hex(d: MessageDigest) = d.digest().joinToString("") { "%02x".format(it) }
    private fun stamp(f: File) = "${f.length()} ${f.lastModified()}"

    /** One small file for each game, because the library and the game are two processes. */
    private fun note(c: Context, f: File) =
        File(c.filesDir, "hashes/" + hex(MessageDigest.getInstance("SHA-256").apply { update(f.path.toByteArray()) }).take(32))

    private fun known(c: Context, f: File): String? = runCatching {
        note(c, f).takeIf { it.isFile }?.readText()?.split('\n')?.takeIf { it.size == 2 && it[0] == stamp(f) && it[1].length == 64 }?.get(1)
    }.getOrNull()

    /** Null after [stop] said so. */
    fun of(c: Context, f: File, stop: () -> Boolean = { false }): String? {
        known(c, f)?.let { return it }
        val before = stamp(f)
        val sum = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val buf = ByteArray(1 shl 18)
            while (true) { if (stop()) return null; val n = i.read(buf); if (n < 0) break; sum.update(buf, 0, n) }
        }
        val r = hex(sum)
        runCatching { note(c, f).apply { parentFile!!.mkdirs() }.writeText("$before\n$r") }
        return r
    }

    /** [game] is null if it was not found. [unread]: large games with other names, which were not compared. */
    class Found(val game: Store.Game?, val unread: Int)

    fun find(c: Context, i: NetInvite, all: Boolean, stop: () -> Boolean): Found {
        val games = Store.scan(c).filter { it.system == i.system }
        games.firstOrNull { known(c, it.file) == i.sha }?.let { return Found(it, 0) }
        val rest = games.filter { known(c, it.file) == null }
        val (first, others) = rest.partition { it.title.equals(Store.cleanTitle(i.title), true) || it.file.length() <= SMALL }
        val check = first.sortedBy { it.file.length() } + if (all) others.sortedBy { it.file.length() } else emptyList()
        for (g in check) { if (stop()) break; if (runCatching { of(c, g.file, stop) }.getOrNull() == i.sha) return Found(g, 0) }
        return Found(null, if (all) 0 else others.size)
    }
}

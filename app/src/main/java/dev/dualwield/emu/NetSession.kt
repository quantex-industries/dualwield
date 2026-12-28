package dev.dualwield.emu

import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.File

/**
 * A game with a libretro core that is played together. The game screen gets it as the extra "net_session":
 * {"mode":"sync"|"packet","slot":0,"delay":0,"name":"Ana"}. Everything but the slot may be left out.
 *
 * packet: every player has an own console and save, and the core emulates its wireless (DS, and GBA with gpSP).
 * sync: one console with several controllers, everybody runs the host's game (N64, and GBA with one shared pad).
 */
class NetSession private constructor(private val sys: Sys, val sync: Boolean, val slot: Int, private val delay: Int, private val name: String) {
    /** Plays the host's game, so nothing of it may touch this player's own save. */
    val guest get() = sync && slot > 0

    val core get() = if (sys == Sys.GBA && !sync) "gpsp" else sys.core

    /** Core options for the session, from what the game would start with alone. */
    fun options(own: Map<String, String>): Map<String, String> {
        // Two DS with one network address do not see each other. Without a firmware file all have the same, so the
        // guests get another one, made from their name. The option "melonds_network_mode" is about the internet only.
        if (!sync) return if (sys != Sys.NDS) emptyMap() else if (slot == 0) own else own + ("melonds_mac_address_mode" to "from-username")
        // Everything that can change what the game does must be equal on all devices.
        return sys.defaults.filterKeys { !Native.netCosmetic(it) } + own.filterKeys(Native::netCosmetic) + when (sys) {
            Sys.N64 -> mapOf("mupen64plus-parallel-rdp-synchronous" to "True", "mupen64plus-parallel-rdp-super-sampled-read-back" to "False")
                // Without its usual renderer this device can only play with others in the same situation: a black picture helps nobody.
                .plus(own.filterKeys { it == "mupen64plus-rdp-plugin" })
            Sys.GBA -> mapOf("mgba_frameskip" to "disabled")
            else -> emptyMap()
        }
    }

    /** Checks the core and picks the save file. Call before the game starts. */
    fun prepare(c: Context, own: File): File {
        if (sync && sys != Sys.N64 && sys != Sys.GBA) error("${sys.label} games can not be played together this way.")
        if (!File(c.applicationInfo.nativeLibraryDir, "libcore_$core.so").exists()) error("This version of DualWield has no core for ${sys.label} link play.")
        Native.prepareNet(if (sync) 1 else 0, slot, if (sys == Sys.NDS) wireless() else name)
        if (guest) return File(folder(c), own.name).also { it.delete() }
        // Another core writes this save now, so keep a copy of how it was.
        if (core != sys.core && own.isFile) own.copyTo(File(own.path + ".before-link"), true)
        return own
    }

    fun folder(c: Context) = File(c.cacheDir, "net_session").apply { mkdirs() }

    /** At most 10 letters that the DS can show. The number keeps the addresses of two players with one name apart. */
    private fun wireless() = name.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }.take(8).ifEmpty { "Player" } + (slot + 1)

    /** Call when the game was started: hands the game channel of the network service to the core. */
    fun connect(c: Context, failed: (String) -> Unit) {
        val open = channel ?: return failed("The network is not available.")
        open(c) { fd -> if (fd == null) failed("The network is not available.") else Native.setNetFd(fd.detachFd(), if (sync) 1 else 0, slot, delay) }
    }

    /** What to tell the player, or null. [event] is described in netplay.h. */
    fun text(event: String): String? {
        val w = event.split(' ')
        val who = w.getOrNull(1)?.toIntOrNull()?.let { if (it == slot) "You" else "Player ${it + 1}" }
        return when (w[0]) {
            "waiting" -> "Waiting for the host"
            "joined" -> "$who joined"
            "left" -> "$who left"
            "syncing" -> "Sending the game to everybody"
            "synced" -> "Playing together"
            "paused" -> if (who == "You") null else "$who paused the game"
            "stalled" -> "Waiting for $who"
            "desync" -> "The games were not equal any more. Starting again from the host's game."
            "refused" -> (if (who == "You") "" else "$who can not join: ") + reason(w.getOrNull(2))
            "ended" -> when (w.getOrNull(1)) {
                "closed" -> "The session has ended"
                "host" -> "The host left"
                "nohost" -> "The host did not answer"
                "network" -> "The connection was lost"
                "dropped" -> "The host went on without you"
                "unsupported" -> "This system can not be played together this way"
                else -> reason(w.getOrNull(1))
            }
            else -> null
        }
    }

    private fun reason(w: String?) = when (w) {
        "version" -> "different versions of DualWield"
        "core" -> "different versions of the emulator core"
        "game" -> "a different game file"
        "settings" -> "different core settings"
        "full" -> "no place for another player"
        "mode" -> "another kind of session"
        "state" -> "the game could not be sent"
        "differs" -> "the games do not stay equal on these devices"
        else -> "unknown reason"
    }

    companion object {
        /** Opens channel 0 of the network service ([ParcelFileDescriptor] from INet.game(0)), or gives null. Set by the network code. */
        @Volatile var channel: ((Context, (ParcelFileDescriptor?) -> Unit) -> Unit)? = null

        fun of(extra: String?, sys: Sys): NetSession? {
            if (extra == null || sys.isSwitch) return null
            val j = runCatching { JSONObject(extra) }.getOrNull() ?: return null
            val slot = j.optInt("slot", 0)
            if (slot !in 0..15) return null
            return NetSession(sys, j.optString("mode", if (sys == Sys.NDS) "packet" else "sync") == "sync", slot, j.optInt("delay", 0).coerceIn(0, 15), j.optString("name").take(24))
        }
    }
}

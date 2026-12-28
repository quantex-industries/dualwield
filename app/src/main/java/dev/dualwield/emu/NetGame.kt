package dev.dualwield.emu

import android.app.Activity
import android.os.Handler
import android.os.Looper
import dev.dualwield.emu.net.EngineLink
import dev.dualwield.emu.net.Net
import dev.dualwield.emu.net.RoomLink
import dev.dualwield.emu.net.XboxLink
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The network side of a game that friends play together: finds out which player this is, and opens the way for the engine. */
class NetGame(private val a: Activity, private val sys: Sys, private val say: (String) -> Unit) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val net = Net(a)
    private val states = LinkedBlockingQueue<JSONObject>()
    private var link: EngineLink? = null

    /** Null: play alone. Blocks for a moment, so not on the main thread. */
    private fun party(): Pair<Int, String>? {
        main.post { net.onState = { states.offer(it) }; net.bind() }
        val end = System.nanoTime() + 15_000_000_000
        while (true) {
            val s = states.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return null
            val p = s.optJSONObject("party") ?: continue
            if (p.optJSONObject("game") == null || !(p.optBoolean("connected") || p.optBoolean("hosting"))) continue
            val slot = p.optInt("slot", -1)
            if (slot in 0..15) return slot to (s.optJSONObject("me")?.optString("name")?.ifEmpty { null } ?: "Player")
        }
    }

    /** For the libretro cores with input sync or wireless of their own. */
    fun session(): NetSession? {
        val (slot, name) = party() ?: return failed()
        NetSession.channel = { _, got -> got(net.game(0)) }
        // The GBA core for one screen reads one controller only, so there it is always the link of two consoles.
        val mode = if (sys == Sys.N64) "sync" else "packet"
        return NetSession.of(JSONObject().put("mode", mode).put("slot", slot).put("name", name).toString(), sys)
    }

    fun room(): RoomLink? {
        val (_, name) = party() ?: return failed()
        val fd = net.game(1) ?: return failed()
        say("Waiting for your friends")
        return RoomLink(fd, name, ::report).also { link = it }
    }

    fun xbox(core: File) {
        party() ?: return failed<Unit>().let { }
        val fd = net.game(1) ?: return failed<Unit>().let { }
        say("Waiting for your friends")
        val l = XboxLink(fd, ::report)
        if (l.open(core, timeoutMs = WAIT)) link = l else { l.close(); say("${l.problem} The game starts without them.") }
    }

    private fun <T> failed(): T? { say("Your friends could not be reached. The game starts without them."); return null }

    private fun report(s: EngineLink.State, text: String) {
        val who = "Player ${(text.toIntOrNull() ?: 0) + 1}"
        when (s) {
            EngineLink.State.READY -> say("Connected. Choose the multiplayer mode of the game.")
            EngineLink.State.JOINED -> say("$who joined")
            EngineLink.State.LEFT -> say("$who left")
            EngineLink.State.LOST -> say("The connection was lost")
            EngineLink.State.ENDED -> say("The session has ended")
        }
    }

    override fun close() { runCatching { link?.close() }; main.post { net.unbind() } }

    companion object {
        /** The session begins when everybody has answered the invite, and that takes a while. */
        const val WAIT = 120_000L
    }
}

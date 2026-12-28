package dev.dualwield.emu.net

import android.os.ParcelFileDescriptor
import dev.dualwield.emu.Logs
import org.json.JSONObject
import java.io.Closeable
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A play session with friends for one engine, over channel 1 of the network service. The kinds are [RoomLink], [XboxLink] and [Ps2Link].
 * Their open functions block, so call them on the thread that starts the game, before the engine loads it.
 */
abstract class EngineLink(channel: ParcelFileDescriptor, private val event: (State, String) -> Unit) : Closeable {
    enum class State { READY, JOINED, LEFT, LOST, ENDED }

    protected val tunnel = UdpTunnel(channel)
    private val started = CountDownLatch(1)
    private val greeted = CountDownLatch(1)
    @Volatile private var hello: JSONObject? = null
    @Volatile protected var closed = false; private set
    /** 0 is the host. */
    @Volatile var slot = -1; private set
    @Volatile var players = 0; private set
    /** Why the last open failed, for the user. */
    var problem = "Your friends could not be reached."; protected set

    private val pump by lazy { thread(name = "net-link") {
        while (!closed) {
            val e = tunnel.next(500)
            if (e.isEmpty()) continue
            if (e == "E") { finish(); break }
            val json = runCatching { JSONObject(e.substring(1)) }.getOrNull() ?: continue
            if (e[0] == 'H') { hello = json; greeted.countDown() } else control(json)
        }
    } }

    private fun control(m: JSONObject) {
        val s = m.optInt("slot", -1)
        when (m.optString("type")) {
            "start" -> if (slot < 0 && s in 0 until SLOTS) {
                players = m.optInt("players").coerceIn(1, SLOTS)
                for (i in 0 until players) tunnel.present(i, true)
                slot = s
                started.countDown()
            }
            "join" -> if (s in 0 until SLOTS && s != slot) { tunnel.present(s, true); report(State.JOINED, "$s") }
            "leave" -> if (s in 0 until SLOTS && s != slot) { tunnel.present(s, false); left(s); report(State.LEFT, "$s") }
            "end" -> finish()
        }
    }

    protected open fun left(slot: Int) {}

    protected fun report(state: State, text: String = "") {
        Logs.add("Friends: ${state.name.lowercase()} $text")
        event(state, text)
    }

    private fun finish() {
        if (closed) return
        closed = true
        started.countDown(); greeted.countDown()
        report(State.ENDED)
    }

    protected fun waitStart(timeoutMs: Long) = (started.also { pump }.await(timeoutMs, TimeUnit.MILLISECONDS) && slot >= 0 && !closed)
        .also { if (!it) problem = "The session with your friends did not start." }

    /** What the host offered. Null if it did not answer or plays with something else. */
    protected fun waitHello(engine: String, timeoutMs: Long): String? {
        tunnel.ask()
        greeted.await(timeoutMs, TimeUnit.MILLISECONDS)
        val h = hello ?: run { problem = "The host does not answer."; return null }
        if (h.optInt("v") != VERSION || h.optString("engine") != engine) { problem = "The host uses another version of DualWield or another engine."; return null }
        return h.optString("key").takeIf { KEY.matches(it) }
    }

    protected fun offer(engine: String, key: String) = tunnel.offer(JSONObject().put("v", VERSION).put("engine", engine).put("key", key).toString())

    /** Every slot but our own. */
    protected fun others(limit: Int) = (0 until limit).filter { it != slot }.fold(0) { m, s -> m or (1 shl s) }

    /** Lets every wait of this link return. The tunnel still works, so that an engine can say goodbye. */
    protected fun endSession() {
        closed = true
        started.countDown(); greeted.countDown()
    }

    override fun close() {
        endSession()
        tunnel.close()
    }

    protected companion object {
        const val SLOTS = 16
        const val VERSION = 1
        private val KEY = Regex("[A-Z2-9]{12}")
        private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        /** Keeps other programs on the device out of the session. 60 bits; all that an engine takes. */
        fun newKey() = SecureRandom().let { r -> String(CharArray(12) { LETTERS[r.nextInt(LETTERS.length)] }) }
        fun freePort() = DatagramSocket(null).use { it.bind(InetSocketAddress(0)); it.localPort }
    }
}

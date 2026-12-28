package dev.dualwield.emu.net

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import org.yuzu.yuzu_emu.NativeLibrary
import org.yuzu.yuzu_emu.network.NetPlayManager
import org.yuzu.yuzu_emu.utils.NativeConfig
import kotlin.concurrent.thread

/**
 * Local wireless play in the Switch engines. The host opens a room on 127.0.0.1, and the guests join it through the tunnel.
 * The room is never public: no list, no account, no token.
 */
class RoomLink(channel: ParcelFileDescriptor, name: String, event: (State, String) -> Unit) : EngineLink(channel, event) {
    /** The engine takes 4 to 20 of these letters, and every name only once. */
    private val base = name.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }.take(14).ifEmpty { "Player" }.padEnd(2, '_').replace('_', '-')
    private var tries = 0
    private var key = ""
    private var guard: Thread? = null
    @Volatile private var code = 0

    private fun tag(slot: Int) = "-${slot + 1}."
    /** The host may still list us under the old name after a lost connection. */
    private fun nick() = base + tag(slot) + (tries++ % 10)

    /** After the engine's initializeSystem and before its run. False: play without friends, see [problem]. */
    fun open(engine: String, title: String, titleId: String, timeoutMs: Long = 30_000): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        fun left() = (end - SystemClock.elapsedRealtime()).coerceAtLeast(1)
        if (!waitStart(left())) return false
        NativeLibrary.netPlay = { type, _ -> if (type in ERRORS) code = type }
        NativeLibrary.initMultiplayer()
        if (slot == 0) {
            key = newKey()
            val id = titleId.toULongOrNull(16)?.toLong() ?: 0
            val port = (1..3).firstNotNullOfOrNull {
                freePort().takeIf { p -> NetPlayManager.netPlayCreateRoom(HOST, p, nick(), title.take(64), id, key, "DualWield", SLOTS, false) == 0 }
            }
            if (port == null || !tunnel.route(others(SLOTS), port, MTU)) { problem = "The room for your friends could not be opened."; NetPlayManager.netPlayLeaveRoom(); return false }
            offer(engine, key)
        } else {
            if (!tunnel.route(1, 0, MTU)) { problem = "The connection to the host could not be opened."; return false }
            key = waitHello(engine, left()) ?: return false
            while (!join()) {
                if (closed || code in FINAL || SystemClock.elapsedRealtime() >= end) {
                    problem = if (code == FULL) "The room of the host is full." else "The room of the host could not be joined."
                    return false
                }
                Thread.sleep(500)
            }
        }
        // With this on, games refuse local wireless play. The engine start sets it again for games without friends.
        NativeConfig.setBoolean("airplane_mode", false)
        report(State.READY)
        guard = thread(name = "net-room") { watch() }
        return true
    }

    private fun join(): Boolean {
        // Also after a failed try: the engine's client can connect only once.
        NetPlayManager.netPlayLeaveRoom()
        tunnel.forget()
        code = 0
        NetPlayManager.netPlayJoinRoom(HOST, tunnel.port(0), nick(), key)
        // The engine itself waits half a second, too short for a far friend.
        for (i in 0 until 50) {
            if (NetPlayManager.netPlayIsJoined()) return true
            if (closed || code != 0) return false
            Thread.sleep(100)
        }
        return false
    }

    /** Joins again after a lost connection. The game itself has to look for the others again then. */
    private fun watch() {
        var lost = false
        try {
            while (!closed) {
                Thread.sleep(1000)
                if (closed || NetPlayManager.netPlayIsJoined()) continue
                if (!lost) { lost = true; report(State.LOST) }
                if (slot != 0 && join()) { lost = false; report(State.READY) }
            }
        } catch (_: InterruptedException) {}
    }

    /** Otherwise the room keeps a player who has gone for up to 30 s. */
    override fun left(slot: Int) {
        if (this.slot != 0 || key.isEmpty() || closed) return
        for (n in NetPlayManager.netPlayRoomInfo().drop(1)) if (n.dropLast(1).endsWith(tag(slot))) NetPlayManager.netPlayKickUser(n)
    }

    override fun close() {
        val open = key.isNotEmpty()
        endSession()
        guard?.let { it.interrupt(); it.join(12_000) }
        if (open) NetPlayManager.netPlayLeaveRoom()
        NativeLibrary.netPlay = null
        super.close()
    }

    private companion object {
        const val HOST = "127.0.0.1"
        /** ENet would use 1392. This leaves room for the heads of the channel and of QUIC in a 1200 byte packet. */
        const val MTU = 1100
        const val FULL = 9
        /** Lost connection to no such user, and kicked and unknown: the engine's NetPlayStatus. */
        val ERRORS = (2..12) + listOf(15, 16)
        /** Wrong version, wrong password, full, banned. */
        val FINAL = setOf(6, 7, FULL, 10)
    }
}

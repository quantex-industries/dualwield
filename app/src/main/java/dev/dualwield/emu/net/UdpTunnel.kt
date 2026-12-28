package dev.dualwield.emu.net

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** UDP over the game channel for engines with network code of their own. Each remote player is a port on 127.0.0.1. See cpp/net/tunnel.h. */
class UdpTunnel(channel: ParcelFileDescriptor) : Closeable {
    private val lock = ReentrantReadWriteLock()
    private var handle = open(channel.detachFd())

    private inline fun <T> use(closed: T, block: (Long) -> T): T = lock.read { if (handle == 0L) closed else block(handle) }

    /** [peers] is a bit mask of slots. [enginePort] 0 means that the engine speaks first. */
    fun route(peers: Int, enginePort: Int, enetMtu: Int = 0) = use(false) { route(it, peers, enginePort, enetMtu) }
    fun port(slot: Int) = use(0) { port(it, slot) }
    fun present(slot: Int, on: Boolean) = use(Unit) { present(it, slot, on) }
    fun offer(hello: String) = use(Unit) { offer(it, hello.toByteArray()) }
    /** After the engine has closed its socket. */
    fun forget() = use(Unit) { forget(it) }
    fun ask() = use(Unit) { ask(it) }
    /** "C" + control message, "H" + the host's hello, "E" at the end, "" after [timeoutMs]. */
    fun next(timeoutMs: Int) = use("E") { String(next(it, timeoutMs)) }
    /** Datagrams out, in, sent as reliable, dropped, bad. */
    fun stats(): LongArray = use(LongArray(5)) { stats(it) }
    override fun close() = lock.write { if (handle != 0L) close(handle); handle = 0 }

    private companion object {
        init { System.loadLibrary("dwtunnel") }
        @JvmStatic external fun open(fd: Int): Long
        @JvmStatic external fun close(handle: Long)
        @JvmStatic external fun route(handle: Long, peers: Int, enginePort: Int, enetMtu: Int): Boolean
        @JvmStatic external fun port(handle: Long, slot: Int): Int
        @JvmStatic external fun present(handle: Long, slot: Int, on: Boolean)
        @JvmStatic external fun offer(handle: Long, hello: ByteArray)
        @JvmStatic external fun forget(handle: Long)
        @JvmStatic external fun ask(handle: Long)
        @JvmStatic external fun next(handle: Long, timeoutMs: Int): ByteArray
        @JvmStatic external fun stats(handle: Long): LongArray
    }
}

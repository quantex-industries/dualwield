package dev.dualwield.emu.net

import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.File

/** System link of the Xbox core: Ethernet frames as UDP datagrams, from every console to every other. */
class XboxLink(channel: ParcelFileDescriptor, event: (State, String) -> Unit) : EngineLink(channel, event) {
    /**
     * Before the core is started, with its option hakux_network off. An unpatched core listens on all interfaces, so that everybody in
     * the same Wi-Fi could send frames to the console. Such a [core] is refused unless [allowOpenPort].
     */
    fun open(core: File, allowOpenPort: Boolean = false, timeoutMs: Long = 30_000): Boolean {
        if (!allowOpenPort && !contains(core, "lanlocal=")) { problem = "This Xbox core can not play with friends yet."; return false }
        if (!waitStart(timeoutMs)) return false
        if (slot >= MAX) { problem = "Xbox games can be played by up to $MAX friends."; return false }
        val port = freePort()
        val peers = others(MAX)
        if (!tunnel.route(peers, port)) { problem = "The connection to your friends could not be opened."; return false }
        val list = (0 until MAX).filter { peers shr it and 1 == 1 }.joinToString(",") { "127.0.0.1:${tunnel.port(it)}" }
        // Read by the core when the console starts, after its options. The core knows no way to have no broadcast address,
        // and this one only leads back to itself.
        Os.setenv(ENV, "net=lan lanlocal=1 lanport=$port lanbcast=127.0.0.1 lanpeers=$list", true)
        report(State.READY)
        return true
    }

    override fun close() { runCatching { Os.unsetenv(ENV) }; endSession(); super.close() }

    private companion object {
        const val ENV = "NC_NET"
        /** The core takes 8 peers. */
        const val MAX = 9

        fun contains(f: File, text: String): Boolean = runCatching {
            val want = text.toByteArray()
            f.inputStream().buffered(1 shl 16).use { s ->
                var hit = 0
                while (true) {
                    val b = s.read()
                    if (b < 0) return@use false
                    hit = if (b == want[hit].toInt()) hit + 1 else if (b == want[0].toInt()) 1 else 0
                    if (hit == want.size) return@use true
                }
                @Suppress("UNREACHABLE_CODE") false
            }
        }.getOrDefault(false)
    }
}

/** "Local Link" of the PS2 core: an Ethernet switch at the host. Set up in the core's own settings file, because it is no core option. */
class Ps2Link(channel: ParcelFileDescriptor, private val system: File, event: (State, String) -> Unit) : EngineLink(channel, event) {
    /**
     * Before the core is started. [system] is the core's system folder. The core of the host listens on all interfaces, and takes only
     * packets that are signed with the session's key. Without [allowOpenPort] only guests can open a link.
     */
    fun open(allowOpenPort: Boolean = false, timeoutMs: Long = 30_000): Boolean {
        if (!file(system).isFile) { problem = "Start a PS2 game once without friends first."; return false }
        if (!waitStart(timeoutMs)) return false
        if (slot >= MAX) { problem = "PS2 games can be played by up to $MAX friends."; return false }
        val key: String
        val port: Int
        if (slot == 0) {
            if (!allowOpenPort) { problem = "This PS2 core can not host a game for friends yet."; return false }
            key = newKey(); port = freePort()
            if (!tunnel.route(others(MAX), port)) { problem = "The connection to your friends could not be opened."; return false }
            offer(ENGINE, key)
        } else {
            if (!tunnel.route(1, 0)) { problem = "The connection to the host could not be opened."; return false }
            key = waitHello(ENGINE, timeoutMs) ?: return false
            port = tunnel.port(0)
        }
        set(system, mapOf("EthEnable" to "true", "EthApi" to "Local Link", "LocalLinkHost" to "${slot == 0}", "LocalLinkAddress" to "127.0.0.1",
            "LocalLinkPort" to "$port", "LocalLinkPeerId" to "${slot + 1}", "LocalLinkRoomCode" to key))
        report(State.READY)
        return true
    }

    override fun close() { off(system); endSession(); super.close() }

    companion object {
        private const val ENGINE = "armsx2"
        /** The host takes 8 guests. */
        private const val MAX = 9
        private fun file(system: File) = File(system, "pcsx2/inis/armsx2-libretro.ini")

        /** Also before every start without friends, because a crash leaves the link switched on. */
        fun off(system: File) { if (file(system).isFile) set(system, mapOf("EthEnable" to "false")) }

        private fun set(system: File, values: Map<String, String>) {
            val f = file(system)
            val old = f.readText()
            val new = edit(old, "DEV9/Eth", values)
            if (new == old) return
            val temp = File(f.path + ".new")
            temp.writeText(new)
            if (!temp.renameTo(f)) temp.delete()
        }

        /** Changes [values] in one section of an INI file and leaves everything else as it is. */
        fun edit(text: String, section: String, values: Map<String, String>): String {
            val out = ArrayList<String>()
            val open = LinkedHashMap(values)
            var inside = false
            fun flush() { if (inside) { val at = out.indexOfLast { it.isNotBlank() } + 1; out.addAll(at, open.map { "${it.key} = ${it.value}" }); open.clear() } }
            for (line in text.trimEnd().lines()) {
                val t = line.trim()
                if (t.startsWith("[") && t.endsWith("]")) { flush(); inside = t == "[$section]"; out += line; continue }
                val k = if (inside && '=' in t) t.substringBefore('=').trim() else ""
                if (k in values) { open.remove(k)?.let { out += "$k = $it" } } else out += line
            }
            flush()
            if (open.isNotEmpty()) { out += ""; out += "[$section]"; open.mapTo(out) { "${it.key} = ${it.value}" } }
            return out.joinToString("\n") + "\n"
        }
    }
}

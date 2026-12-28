package dev.dualwield.emu

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.dualwield.emu.net.Net
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The real network behind the screens. [Net] wants the main thread for binding, while [NetHub] works on its own one. */
internal class NetReal(c: Context) : NetLink {
    private val main = Handler(Looper.getMainLooper())
    private val net = Net(c)
    private val ready = CountDownLatch(1)

    override fun listen(event: (String) -> Unit) { main.post {
        net.onState = { ready.countDown(); event("""{"type":"state"}""") }
        net.onEvent = { event(it.toString()) }
        net.bind()
    } }

    override fun state(): String {
        ready.await(10, TimeUnit.SECONDS)
        return checkNotNull(net.state).toString()
    }

    override fun command(json: String) {
        val o = JSONObject(json)
        net.command(o.getString("do"), *o.keys().asSequence().filter { it != "do" }.map { it to o.opt(it) }.toList().toTypedArray())
    }

    override fun chat(with: String, before: Long) = net.chat(with, before).toString()
    override fun close() { main.post { net.unbind() } }
}

package dev.dualwield.emu.net

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import org.json.JSONArray
import org.json.JSONObject

/**
 * The way to the network service from the UI and the game process.
 *
 *     val net = Net(context).apply { onState = { ... }; onEvent = { ... }; bind() }   // later: net.unbind()
 *
 * Callbacks come on the main thread. The service, and with it "online", lasts as long as somebody is bound or a party exists.
 */
class Net(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var bound = false
    private val waiting = ArrayDeque<String>()
    @Volatile private var service: INet? = null

    /** The last known state (net/README.md), null until the service has answered. */
    @Volatile var state: JSONObject? = null
        private set
    val connected get() = service != null

    /** Friends, party, invites or settings changed; also called once after binding. */
    var onState: ((JSONObject) -> Unit)? = null
    /** "chat", "invite", "request" and "error" events. */
    var onEvent: ((JSONObject) -> Unit)? = null

    private val events = object : INetEvents.Stub() {
        override fun event(json: String) {
            val e = JSONObject(json)
            if (e.optString("type") == "state") refresh() else main.post { if (bound) onEvent?.invoke(e) }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = INet.Stub.asInterface(binder)
            service = s
            val send = synchronized(waiting) { waiting.toList().also { waiting.clear() } }
            // The first call may wait for the library to load.
            Thread {
                try {
                    s.listen(events)
                    send.forEach(s::command)
                } catch (_: RemoteException) {}
                refresh()
            }.start()
        }
        // Android starts the service again by itself after a crash ...
        override fun onServiceDisconnected(name: ComponentName) { service = null }
        // ... but not after an update of the app
        override fun onBindingDied(name: ComponentName) {
            if (bound) { unbind(); bind() }
        }
    }

    private fun refresh() {
        val s = try { service?.state()?.let(::JSONObject) } catch (_: RemoteException) { null } ?: return
        main.post { if (bound) { state = s; onState?.invoke(s) } }
    }

    /** Main thread. */
    fun bind() {
        if (!bound) bound = app.bindService(Intent(app, NetService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    /** Main thread. */
    fun unbind() {
        if (!bound) return
        bound = false
        try { service?.unlisten(events) } catch (_: RemoteException) {}
        service = null
        app.unbindService(connection)
    }

    /** `command("add", "code" to text)`. Problems come back as an "error" event. Before the service is there it waits. */
    fun command(what: String, vararg args: Pair<String, Any?>) {
        val j = JSONObject().put("do", what)
        args.forEach { (k, v) -> j.put(k, v) }
        val s = service
        if (s == null) synchronized(waiting) { if (waiting.size < 32) waiting += j.toString() }
        else try { s.command(j.toString()) } catch (_: RemoteException) {}
    }

    /** Up to 50 messages, oldest first; `before` = id of the oldest message that is already known, 0 = the newest ones. */
    fun chat(with: String, before: Long = 0): JSONArray =
        try { service?.chat(with, before)?.let(::JSONArray) } catch (_: RemoteException) { null } ?: JSONArray()

    /** Opens the game channel (0 = netpacket and input sync, 1 = UDP tunnel). Closing it leaves the game. */
    fun game(channel: Int): ParcelFileDescriptor? =
        try { service?.game(channel) } catch (_: RemoteException) { null }
}

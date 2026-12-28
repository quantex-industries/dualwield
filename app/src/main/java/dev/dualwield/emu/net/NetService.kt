package dev.dualwield.emu.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteCallbackList
import android.util.Log
import dev.dualwield.emu.MainActivity
import dev.dualwield.emu.R
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Friends, party and game packets, in a process of their own (":net"). It lives while somebody is bound to it, and as a
 * foreground service while a party exists, so that a party survives leaving the app. The network itself is off until the
 * user switches it on (command "on").
 */
class NetService : Service() {
    private val listeners = RemoteCallbackList<INetEvents>()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var ready: Future<Boolean>
    @Volatile private var alive = true
    private var foreground = false
    /** Asked for the start; Android insists on startForeground() after that, so nothing may stop the service before. */
    private var starting = false
    private var members = 0

    private val binder = object : INet.Stub() {
        override fun state(): String = (if (up()) NetNative.state() else null) ?: UNAVAILABLE
        override fun command(json: String) { if (up()) NetNative.command(json) }
        override fun chat(with: String, before: Long): String = (if (up()) NetNative.chat(with, before) else null) ?: "[]"
        override fun listen(events: INetEvents) { listeners.register(events) }
        override fun unlisten(events: INetEvents) { listeners.unregister(events) }
        override fun game(channel: Int): ParcelFileDescriptor? {
            val fd = if (up()) NetNative.game(channel) else -1
            return if (fd >= 0) ParcelFileDescriptor.adoptFd(fd) else null
        }
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = changed()
        private fun changed() { work.execute { if (alive && up()) NetNative.networkChanged() } }
    }

    private fun up() = try { ready.get() } catch (_: Exception) { false }

    override fun onCreate() {
        super.onCreate()
        val app = applicationContext
        // On one thread, so that a new service waits until the one before has said goodbye.
        ready = work.submit(Callable {
            try {
                System.loadLibrary("dwnet")
                NetNative.start(app, File(app.filesDir, "net").path)
            } catch (e: Throwable) {
                Log.w("DualWield", "network library: $e")
                false
            }
        })
        Thread({ events() }, "net-events").start()
        try {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        } catch (e: RuntimeException) {
            Log.w("DualWield", "network callback: $e")
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        alive = false
        try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) } catch (_: RuntimeException) {}
        listeners.kill()
        work.execute { try { NetNative.stop() } catch (_: UnsatisfiedLinkError) {} }
        super.onDestroy()
    }

    private fun events() {
        if (!up()) return
        while (alive) {
            val e = NetNative.next() ?: continue
            if (!alive) return
            if (JSONObject(e).optString("type") == "state") {
                val n = NetNative.state()?.let { JSONObject(it) }?.optJSONObject("party")?.optJSONArray("members")?.length() ?: 0
                main.post { party(n) }
            }
            synchronized(listeners) {
                for (i in 0 until listeners.beginBroadcast()) {
                    try { listeners.getBroadcastItem(i).event(e) } catch (_: Exception) {}
                }
                listeners.finishBroadcast()
            }
        }
    }

    // ---- foreground while a party exists ----

    private fun party(count: Int) {
        if (!alive || count == members) return
        members = count
        if (count > 0 && !foreground) {
            try {
                startForegroundService(Intent(this, NetService::class.java))
                foreground = true
                starting = true
            } catch (e: IllegalStateException) {
                // Android does not allow it from the background; the party then lives as long as the app is open
                Log.w("DualWield", "foreground: $e")
                members = 0
            }
        } else if (starting) {
            return // onStartCommand sees the new number
        } else if (count > 0) {
            getSystemService(NotificationManager::class.java).notify(ID, notification())
        } else if (foreground) {
            quiet()
        }
    }

    private fun quiet() {
        foreground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == LEAVE) {
            work.execute { if (up()) NetNative.command("""{"do":"party_leave"}""") }
            return START_NOT_STICKY
        }
        starting = false
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(ID, notification())
        } catch (e: RuntimeException) {
            Log.w("DualWield", "foreground: $e")
        }
        if (members == 0) quiet() // the party ended in the meantime
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Party", NotificationManager.IMPORTANCE_LOW))
        val fixed = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), fixed)
        val leave = PendingIntent.getService(this, 1, Intent(this, NetService::class.java).setAction(LEAVE), fixed)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("DualWield party")
            .setContentText(if (members == 1) "Waiting for friends" else "$members players")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Leave party", leave).build())
            .build()
    }

    private companion object {
        const val ID = 41
        const val CHANNEL = "party"
        const val LEAVE = "dev.dualwield.emu.net.LEAVE"
        const val UNAVAILABLE = """{"on":false,"status":"unavailable","friends":[],"requests":[],"pending":[],"blocked":[],"invites":[],"party":null}"""
        val work = Executors.newSingleThreadExecutor()
    }
}

package dev.dualwield.emu

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * The home button of a handheld opens the guide while DualWield is in front. Android keeps that button from apps, and
 * only an accessibility service may ask for it. This one asks for keys only: it can not read the screen, and it lets
 * everything through but this one button.
 */
class HomeKeyService : AccessibilityService() {
    private var last = 0L
    private var ours = false

    override fun onKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode != KeyEvent.KEYCODE_HOME) return false
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
            // Twice in a row leaves DualWield, so there is always a way out.
            val again = e.eventTime - last < TWICE
            last = e.eventTime
            ours = HomeKeyLink.front != null
            if (ours && again) {
                last = 0
                HomeKeyLink.send(CANCEL)
                performGlobalAction(GLOBAL_ACTION_HOME)
                return true
            }
        }
        return ours && HomeKeyLink.send(e.action)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {}
    override fun onInterrupt() {}

    private companion object {
        const val TWICE = 400L
    }
}

private const val CANCEL = 9
private const val FRONT = 1
private const val AWAY = 2

/** Lives beside [HomeKeyService] and knows which screen of DualWield is in front, also one of the process of a game. */
class HomeKeyLink : Service() {
    private val inbox = Messenger(Handler(Looper.getMainLooper()) { m ->
        val from = m.replyTo
        if (m.what == FRONT && from != null) {
            front = from
            // A game that crashed must not keep the button.
            runCatching { from.binder.linkToDeath({ main.post { if (front == from) front = null } }, 0) }.onFailure { front = null }
        } else if (m.what == AWAY && front == from) front = null
        true
    })

    override fun onBind(i: Intent): IBinder = inbox.binder
    override fun onUnbind(i: Intent): Boolean { front = null; return false }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        internal var front: Messenger? = null

        /** False: nobody is there, so Android shall have the button. */
        internal fun send(action: Int): Boolean {
            val to = front ?: return false
            return try { to.send(Message.obtain(null, action)); true } catch (_: RemoteException) { front = null; false }
        }
    }
}

/** The part of one activity. [resume] and [pause] belong into the functions of the same name. */
class HomeKey(private val a: Activity) {
    private var hub: Messenger? = null
    private var bound = false
    private var down = 0L

    private val me = Messenger(Handler(Looper.getMainLooper()) { m ->
        // From here on it is the Xbox button: a short press opens the guide, and holding it records.
        val now = SystemClock.uptimeMillis()
        if (m.what == KeyEvent.ACTION_DOWN) down = now
        val cancel = m.what == CANCEL
        a.dispatchKeyEvent(KeyEvent(down, now, if (m.what == KeyEvent.ACTION_DOWN) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_MODE, 0, 0, -1, 0,
            if (cancel) KeyEvent.FLAG_CANCELED else 0))
        true
    })

    private val link = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) { hub = Messenger(b); tell(FRONT) }
        override fun onServiceDisconnected(n: ComponentName) { hub = null }
    }

    private fun tell(what: Int) { runCatching { hub?.send(Message.obtain(null, what).apply { replyTo = me }) } }

    fun resume() {
        if (!on(a)) return
        bound = a.bindService(Intent(a, HomeKeyLink::class.java), link, Context.BIND_AUTO_CREATE)
    }

    fun pause() {
        if (!bound) return
        tell(AWAY)
        bound = false; hub = null
        a.unbindService(link)
    }

    companion object {
        private fun name(c: Context) = ComponentName(c, HomeKeyService::class.java)

        fun on(c: Context): Boolean = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').any { ComponentName.unflattenFromString(it) == name(c) }

        /** Explains it, then opens Android's page. */
        fun setUp(a: Activity) {
            if (on(a)) {
                a.glassMessage("The home button opens the menu", "While DualWield is open, the home button opens its menu. Press it twice quickly to go to your home screen.\n\n" +
                    "To turn this off, open Android's accessibility settings.", "Open settings", "Close") { settings(a) }
                return
            }
            a.glassMessage("Use the home button for the menu?", "Android only lets an accessibility service use the home button. Turn on \u201CDualWield home button\u201D under Accessibility.\n\n" +
                "It only uses the home button, only while DualWield is open, and it can't read your screen. Press the button twice quickly to go to your home screen.", "Open settings", "Not now") { settings(a) }
        }

        /** Android blocks this switch for apps that did not come from a store until the user allows it. */
        fun blocked(a: Activity) = a.glassMessage("Android says \u201CRestricted setting\u201D?", "Open the app info of DualWield, tap the three dots at the top right and choose \u201CAllow restricted settings\u201D. " +
            "Then turn on \u201CDualWield home button\u201D under Accessibility again.\n\nThe three dots only show that after Android has blocked the switch once.", "Open app info", "Close") {
            open(a, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", a.packageName, null)))
        }

        private fun settings(a: Activity) = open(a, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        private fun open(a: Activity, i: Intent) { runCatching { a.startActivity(i) }.onFailure { a.glassMessage("Settings can't be opened", "Open Android's settings and look for Accessibility.") } }

        /** Once, on the handhelds with such a button. */
        fun offer(a: Activity) {
            val p = Store.prefs(a)
            if (!android.os.Build.MANUFACTURER.equals("AYN", true) || p.getBoolean("asked_home_key", false) || on(a)) return
            p.edit().putBoolean("asked_home_key", true).apply()
            setUp(a)
        }
    }
}

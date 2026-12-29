package dev.dualwield.emu

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast

/**
 * DualWield's own apps, and the ones it works with. [update] checks for an update of the app. [drivers] opens the choice of the
 * graphics driver, for N64 or for all other systems (null). Both are null while a game runs, because they only work without one.
 */
fun GuideBuilder.storePage(a: Activity, update: (() -> Unit)?, drivers: ((Sys?) -> Unit)?) {
    Shop.refresh(a)
    val free = update != null
    fun card(app: ShopApp, large: Boolean = false) = line { c -> val v = AppCard(c, a, app, large) { rebuild() }; GuideLine(v, listOf(GuideCell(v, "app ${app.id}") { open(appSheet(a, app, free, update)) })) }
    card(Shop.dualwield, true)
    val own = Shop.own()
    if (own.isNotEmpty()) { heading("DualWield apps"); own.forEach { card(it) } }
    heading("Works with DualWield")
    Shop.works(a).forEach { card(it) }
    if (own.isEmpty()) note("New DualWield apps will appear here.")
    if (drivers != null) {
        heading("Graphics drivers")
        row(MenuItem("All systems but N64", driverName(a, null), "driver") { drivers(null) })
        row(MenuItem("N64", driverName(a, Sys.N64), "driver") { drivers(Sys.N64) })
    }
    if (!free) note("Quit the game to install apps, updates and graphics drivers.")
}

/** One app with everything about it. [free]: no game is running, so something can be installed. */
fun GuideBuilder.appSheet(a: Activity, app: ShopApp, free: Boolean, update: (() -> Unit)?): GuideSheet {
    val me = app === Shop.dualwield
    fun state() = if (me) null else Shop.state(a, app)
    return GuideSheet({ app.name }, { app.maker }, stamp = { listOf(state(), Shop.problem(app), Shop.release(app)?.tag) }) {
        val now = state()
        val get = { if (Update.mayInstall(a)) Shop.get(a, app) else a.glassMessage("Allow installing apps", "Android asks once whether DualWield may install apps. Allow it, come back, and choose ${app.name} again.", "Open settings", "Cancel") {
            runCatching { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}"))) } } }
        val press: (() -> Unit)? = when {
            me -> update
            now == Shop.State.HERE -> ({ launch(a, app) })
            free && (now == Shop.State.GET || now == Shop.State.UPDATE) -> ({ get() })
            else -> null
        }
        view(AppCard(a, a, app, true, open = false, press = press) { rebuild() }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = a.dp(12) })
        Shop.problem(app)?.let { text(it) }
        text(app.about)
        if (me) text("Built in: " + Sys.entries.filter { External.app(a, it) == null && (!it.isSwitch || Switch.available(a, it == Sys.SWITCH2)) }.joinToString(", ") { it.label } + ".")
        val r = Shop.release(app)
        val facts = listOfNotNull(
            (if (me) Update.version(a) else Shop.version(a, app))?.let { "Installed: $it" },
            r?.let { "Newest: ${it.tag}, ${it.date}" }, r?.let { "Download: ${it.size / 1_000_000} MB" }, "From: github.com/${app.repo}")
        text(facts.joinToString("\n"))
        r?.let { plain(it.notes) }?.takeIf { it.isNotEmpty() }?.let { text("What is new\n$it") }
        if (!me) text("${app.name} is made by ${app.maker}. It comes straight from its own release page, and Android asks before it is installed.")
        if (!free && now != Shop.State.HERE) text("Quit the game first to install or update.")
        val page = MenuItem("Its page", null, "link") { browse(a, app.page) }
        val start = MenuItem("Open", null, "play") { launch(a, app) }
        when {
            me -> foot(*listOfNotNull(update?.let { MenuItem("Check for an update", null, "download", it) }, page).toTypedArray())
            now == Shop.State.LOADING -> foot(MenuItem("Stop", null, "close") { Shop.cancel() }, page)
            now == Shop.State.INSTALLING -> foot(MenuItem("Ask again", null, "restart") { get() }, page)
            now == Shop.State.HERE -> foot(start, page)
            !free -> foot(page)
            now == Shop.State.UPDATE -> foot(MenuItem("Update", null, "download") { get() }, start)
            else -> foot(MenuItem("Get", null, "download") { get() }, page)
        }
    }
}

/** Release notes without the signs of their markup. */
private fun plain(s: String): String {
    val t = s.replace("\r", "").replace(Regex("(?s)<!--.*?-->|<[^>]{1,300}>|```.*?```"), "").replace(Regex("!\\[[^]]*]\\([^)]*\\)"), "").replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
        .lines().map { it.trim().trimStart('#', '>', ' ').replace(Regex("^[*-] "), "\u2022 ").replace("**", "").replace("`", "") }.filter { it.isNotEmpty() && !it.startsWith("---") && !it.startsWith("|") && !it.startsWith("http") }
    val text = t.take(12).joinToString("\n") { it.take(160) }
    return text.take(700).filterNot { it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
}

/** Icon, name, one line and a button that follows the download by itself. [large]: the one on top. */
@SuppressLint("ViewConstructor")
private class AppCard(c: Context, private val a: Activity, private val app: ShopApp, large: Boolean, private val open: Boolean = true, press: (() -> Unit)? = null, private val news: () -> Unit) : LinearLayout(c) {
    private val button = c.label("", 13f, 700).apply {
        gravity = Gravity.CENTER
        minWidth = c.dp(68)
        setPadding(c.dp(13), c.dp(9), c.dp(13), c.dp(9))
    }
    private var was: Any? = null
    private val follow = { show(true) }

    init {
        gravity = Gravity.CENTER_VERTICAL
        val m = c.dp(if (large) 14 else 11)
        setPadding(m, m, m, m)
        val size = c.dp(if (large) 64 else 50)
        addView(icon(c, a, app, size), LayoutParams(size, size).apply { marginEnd = c.dp(13) })
        addView(LinearLayout(c).apply {
            orientation = VERTICAL
            addView(c.label(app.name, if (large) 18f else 15f, 700))
            addView(c.label(app.line, 12f, 450, INK_MUTED, 2).apply { setPadding(0, c.dp(5), 0, 0); setLineSpacing(0f, 1.15f) })
        }, LayoutParams(0, -2, 1f))
        addView(button, LayoutParams(-2, -2).apply { marginStart = c.dp(10) })
        if (press != null) { button.isFocusable = false; button.minHeight = c.dp(44); button.setOnClickListener { Feedback.give(Feedback.Kind.TAP); press() } }
        show(false)
    }

    private fun show(tell: Boolean) {
        val s = if (app === Shop.dualwield) null else Shop.state(a, app)
        val new = s == null && Notices.all(a).any { it.kind == Notices.Kind.UPDATE }
        button.text = when (s) {
            null -> if (new) "Update" else Update.version(a)
            Shop.State.GET -> "Get"
            Shop.State.UPDATE -> "Update"
            Shop.State.LOADING -> "${Shop.percent}%"
            Shop.State.INSTALLING -> "Installing"
            Shop.State.HERE -> if (open) "Installed" else "Open"
        }
        val strong = new || s == Shop.State.GET || s == Shop.State.UPDATE || (s == Shop.State.HERE && !open)
        button.setTextColor(if (strong) BG else INK_MUTED)
        button.background = GradientDrawable().apply { cornerRadius = 100 * resources.displayMetrics.density; setColor(if (strong) INK else 0x1FFFFFFF) }
        contentDescription = "${app.name}. ${app.line}. ${button.text}"
        // The page around this has other items now.
        val now = listOf(s, Shop.problem(app), Shop.release(app)?.tag, Shop.own().size)
        if (tell && open && now != was) post { if (isAttachedToWindow) news() }
        was = now
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); Shop.watch(follow); show(false) }
    override fun onDetachedFromWindow() { Shop.unwatch(follow); super.onDetachedFromWindow() }
}

/** The app's own icon if it is installed, else a symbol on its colour. */
private fun icon(c: Context, a: Activity, app: ShopApp, size: Int): View {
    val real = Shop.installed(a, app)?.let { p -> runCatching { a.packageManager.getApplicationIcon(p) }.getOrNull() }
    val round = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, size * 0.23f) }
    if (real != null) return ImageView(c).apply { setImageDrawable(real); outlineProvider = round; clipToOutline = true }
    val hsv = FloatArray(3).also { Color.colorToHSV(app.color, it) }
    val dark = Color.HSVToColor(floatArrayOf((hsv[0] + 24) % 360, hsv[1], hsv[2] * 0.5f))
    return FrameLayout(c).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(app.color, dark))
        outlineProvider = round; clipToOutline = true
        addView(ImageView(c).apply { setImageDrawable(IconDrawable(app.icon, Color.WHITE)) }, FrameLayout.LayoutParams(size / 2, size / 2, Gravity.CENTER))
    }
}

private fun driverName(a: Activity, s: Sys?) = Driver.selected(a, s).let { id ->
    // The bundled ones have no name before their first use.
    Driver.name(a, id) ?: if (id == Driver.TURNIP || id == Driver.TURNIP_N64) "Mesa Turnip" else "System driver"
}

private fun launch(a: Activity, app: ShopApp) {
    val i = Shop.installed(a, app)?.let { a.packageManager.getLaunchIntentForPackage(it) }
    val on = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
    runCatching { a.startActivity(i!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), on) }.onFailure { Toast.makeText(a, "${app.name} could not be opened", Toast.LENGTH_SHORT).show() }
}

/** On the main screen, also if the guide is on the lower one. */
private fun browse(a: Activity, url: String) {
    val on = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
    runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), on) }
        .onFailure { Toast.makeText(a, "No browser was found", Toast.LENGTH_SHORT).show() }
}

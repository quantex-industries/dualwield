package dev.dualwield.emu

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import java.text.Normalizer
import kotlin.concurrent.thread

/**
 * The library for the guide, also in the process of a game, which does not have it otherwise. Main thread only.
 * [get] is null while it is read for the first time; then [ready] is called once. A list that is old is read again in the background.
 */
object GuideLibrary {
    private const val FRESH = 5 * 60_000L
    private val ui = Handler(Looper.getMainLooper())
    private var games: List<Store.Game>? = null
    private var time = 0L
    private var busy = false
    private var waiting: (() -> Unit)? = null

    fun get(c: Context, ready: () -> Unit): List<Store.Game>? {
        if (games == null) waiting = ready
        if (!busy && (games == null || System.currentTimeMillis() - time !in 0 until FRESH)) {
            busy = true
            val app = c.applicationContext
            thread {
                val found = if (Store.hasAccess(app)) runCatching { Store.scan(app) }.getOrDefault(emptyList()) else emptyList()
                ui.post { games = found; time = System.currentTimeMillis(); busy = false; waiting?.invoke(); waiting = null }
            }
        }
        return games
    }
}

/** What stays the same while the page is built again. Make one for each guide. */
class SearchState {
    internal var text = ""
    /** The Android keyboard is open, so the letters of the page are not needed. */
    internal var typing = false
    internal var room = STEP
    private var from: List<Store.Game>? = null
    private var index = emptyList<Entry>()

    private class Entry(val game: Store.Game) {
        val title = plain(game.title)
        val words = title.split(' ')
        val system = plain(game.system.label).split(' ') + game.system.id
    }

    /** Every word has to be in the title or name the system. Titles that begin with the text come first. */
    internal fun find(games: List<Store.Game>): List<Store.Game> {
        if (games !== from) { from = games; index = games.map(::Entry) }
        val q = plain(text)
        if (q.isEmpty()) return emptyList()
        val words = q.split(' ')
        return index.filter { e -> words.all { w -> w in e.title || e.system.any { it.startsWith(w) } || Sys.byId(w) == e.game.system } }
            .sortedBy { e -> if (e.title.startsWith(q)) 0 else if (e.words.any { it.startsWith(words[0]) }) 1 else 2 }
            .map { it.game }
    }

    internal companion object {
        const val STEP = 25
        const val MOST = 40
        private val MARKS = Regex("\\p{Mn}+")
        private val OTHER = Regex("[^\\p{L}\\p{N}]+")
        /** "Pokemon" also finds the title with an accent, and signs do not matter. */
        fun plain(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKD).replace(MARKS, "").lowercase().replace("'", "").replace("\u2019", "").replace(OTHER, " ").trim()
    }
}

/** [games] gives null while the library is read. [open] is told which game was chosen. */
fun GuideBuilder.searchPage(a: Activity, s: SearchState, games: () -> List<Store.Game>?, open: (Store.Game) -> Unit) {
    fun type(t: String) { s.text = t.trimStart().take(SearchState.MOST); s.room = SearchState.STEP; rebuild() }
    fun keyboard() {
        if (s.typing || a.isFinishing) return
        s.typing = true
        rebuild()
        a.searchInput(s.text, { t -> type(t); games().let { said(s, it, it?.let(s::find).orEmpty()) } }) { s.typing = false; rebuild() }
    }
    val all = games()
    val found = all?.let(s::find).orEmpty()
    line { c ->
        val v = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = c.dp(60)
            setPadding(c.dp(14), c.dp(8), c.dp(14), c.dp(8))
            addView(ImageView(c).apply { setImageDrawable(IconDrawable("search", INK)) }, LinearLayout.LayoutParams(c.dp(22), c.dp(22)).apply { marginEnd = c.dp(14) })
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(c.label(if (s.text.isEmpty()) "Search your library" else s.text + "|", 17f, 600, if (s.text.isEmpty()) INK_MUTED else INK))
                // The letters push the list down, so the first results are also named here.
                addView(c.label(said(s, all, found), 12f, 450, INK_MUTED).apply { setPadding(0, c.dp(5), 0, 0) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            contentDescription = if (s.text.isEmpty()) "Search your library. Opens the keyboard" else "${s.text}. ${said(s, all, found)}. Opens the keyboard"
        }
        GuideLine(v, listOf(GuideCell(v, "query", null) { keyboard() }))
    }
    if (!s.typing) {
        for (part in "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".chunked(9))
            keyRow(*part.map { l -> MenuItem("$l") { type(s.text + if (s.text.isEmpty()) l else l.lowercaseChar()) } }.toTypedArray())
        keyRow(MenuItem("Space") { if (s.text.isNotEmpty() && !s.text.endsWith(' ')) type(s.text + " ") }, MenuItem("Delete", null, "back") { type(s.text.dropLast(1)) },
            MenuItem("Clear") { type("") }, MenuItem("Keyboard") { keyboard() })
    }
    if (found.isEmpty()) return
    heading(if (found.size == 1) "1 game" else "${found.size} games")
    for (g in found.take(s.room)) row(MenuItem(g.title, g.system.label, g.system.symbol()) { open(g) })
    if (found.size > s.room) row(MenuItem("Show more", "${found.size - s.room} left", "next") { s.room += SearchState.STEP; rebuild() })
}

/** One line about the results. */
private fun said(s: SearchState, games: List<Store.Game>?, found: List<Store.Game>) = when {
    games == null -> "Reading your library"
    games.isEmpty() -> "Your library is empty"
    s.text.isBlank() -> "A title or a system, like GBA"
    found.isEmpty() -> "Nothing found"
    else -> "${found.size}: " + found.take(3).joinToString(", ") { it.title }
}

/**
 * A field for the Android keyboard. It is a window of its own on the main screen, because neither the guide nor the lower
 * screen can have the focus. It stays at the top right, so the guide at the left can be seen while it changes.
 * [typed] is called for every change and answers with a line about the results.
 */
@SuppressLint("SetTextI18n")
private fun Activity.searchInput(value: String, typed: (String) -> String, closed: () -> Unit) {
    val result = label("", 13f, 450, INK_MUTED, 2)
    val field = EditText(this).apply {
        setText(value)
        setSelection(length())
        hint = "Title or system"
        textSize = 17f
        typeface = Type.of(context, 500)
        setTextColor(INK)
        setHintTextColor(0x80FFFFFF.toInt())
        setPadding(dp(16), dp(10), dp(16), dp(10))
        minHeight = dp(48)
        filters = arrayOf(InputFilter.LengthFilter(SearchState.MOST))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        // Not the full-screen editor that Android likes to show in landscape.
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_SEARCH
        isSingleLine = true
        defaultFocusHighlightEnabled = false
        background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0x1FFFFFFF); setStroke(dp(1), 0x59FFFFFF) }
    }
    val dialog = object : Dialog(this, R.style.DualWield_Glass) {
        private var armed = 0
        /** B, Start and the Xbox button close it, on release, so the guide does not see half of the press. */
        override fun dispatchKeyEvent(e: KeyEvent): Boolean = when (e.keyCode) {
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_MODE -> {
                if (e.action == KeyEvent.ACTION_DOWN) { if (e.repeatCount == 0) armed = e.keyCode }
                else if (armed == e.keyCode) { armed = 0; if (!e.isCanceled) dismiss() }
                true
            }
            else -> super.dispatchKeyEvent(e)
        }
    }
    val keyboard = getSystemService(InputMethodManager::class.java)
    fun show() { keyboard.showSoftInput(field, 0) }
    field.setOnClickListener { show() }
    field.setOnEditorActionListener { _, action, e ->
        // Enter on a real keyboard comes twice, for down and up.
        if (action != EditorInfo.IME_ACTION_UNSPECIFIED || e?.action == KeyEvent.ACTION_DOWN) dialog.dismiss()
        true
    }
    field.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { result.text = typed(s.toString()) }
    })
    dialog.setContentView(LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = glassPanel()
        setPadding(dp(14), dp(14), dp(14), dp(14))
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(field, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pill("Done") { dialog.dismiss() }.apply { isSelected = true; isFocusableInTouchMode = false }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }, LinearLayout.LayoutParams(-1, -2))
        addView(result.apply { setPadding(dp(6), dp(10), dp(6), 0) }, LinearLayout.LayoutParams(-1, -2))
    })
    dialog.setCanceledOnTouchOutside(true)
    dialog.setOnDismissListener { Feedback.closed(); closed() }
    dialog.window?.apply {
        setLayout(minOf(dp(380), resources.displayMetrics.widthPixels - dp(24)), -2)
        setGravity(Gravity.TOP or Gravity.END)
        attributes = attributes.apply { x = dp(12); y = dp(12) }
        @Suppress("DEPRECATION")
        setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        // Not over the bars of the system, but they do not come back over a game either.
        if (Build.VERSION.SDK_INT >= 30 && this@searchInput.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.statusBars()) == false) {
            insetsController?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController?.hide(WindowInsets.Type.systemBars())
        }
    }
    // The keyboard only comes to a window that has the focus, and that is a moment after it appeared.
    field.viewTreeObserver.addOnWindowFocusChangeListener { on -> if (on) field.post { field.requestFocus(); show() } }
    result.text = typed(value)
    runCatching { dialog.show() }.onSuccess { Feedback.opened(); field.requestFocus() }.onFailure { closed() }
}

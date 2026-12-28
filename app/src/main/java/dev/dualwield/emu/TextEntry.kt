package dev.dualwield.emu

import android.app.Activity
import android.app.Dialog
import android.content.ClipboardManager
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Asks for one line of text with the Android keyboard. It is a window of its own on the main screen, because the pause
 * guide has no focus and the window on the lower screen can not get any. [paste] adds a button for that, since a
 * controller can not hold a finger on the field. Start or Enter confirms. [onText] gets the text without spaces at the ends.
 */
fun Activity.glassInput(title: String, text: String?, value: String, max: Int, done: String, code: Boolean = false, sentences: Boolean = false,
    paste: Boolean = false, onClosed: () -> Unit = {}, onText: (String) -> Unit): Dialog {
    val dialog = GlassDialog(this, 620, onClosed)
    // Lying down the keyboard leaves room for little more than the field.
    val flat = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    dialog.header(title, text.takeIf { !flat })
    val field = EditText(this).apply {
        setText(value)
        setSelection(value.length.coerceAtMost(length()))
        hint = if (flat) text else null
        textSize = 16f
        typeface = Type.of(context, 500)
        setTextColor(INK)
        setHintTextColor(0x80FFFFFF.toInt())
        setPadding(dp(16), dp(12), dp(16), dp(12))
        minHeight = dp(48)
        filters = arrayOf(InputFilter.LengthFilter(max))
        inputType = InputType.TYPE_CLASS_TEXT or (if (code) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else 0) or
            (if (sentences) InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT else 0)
        // Not the full-screen editor that Android likes to show in landscape.
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or (if (sentences) EditorInfo.IME_ACTION_SEND else EditorInfo.IME_ACTION_DONE)
        isSingleLine = true
        defaultFocusHighlightEnabled = false
        contentDescription = title
        background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0x1FFFFFFF); setStroke(dp(1), 0x59FFFFFF) }
    }
    val keyboard = getSystemService(InputMethodManager::class.java)
    var over = false
    fun finish() {
        val t = field.text.toString().trim()
        if (t.isEmpty() || over) return
        over = true
        keyboard.hideSoftInputFromWindow(field.windowToken, 0)
        dialog.close { onText(t) }
    }
    field.setOnEditorActionListener { _, action, _ -> if (action != EditorInfo.IME_ACTION_UNSPECIFIED) { finish(); true } else false }
    field.setOnClickListener { keyboard.showSoftInput(field, 0) }
    dialog.enter = ::finish
    val buttons = ArrayList<TextView>()
    if (paste) buttons += pill("Paste") {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
        if (clip != null) { field.setText(clip.take(max)); field.setSelection(field.length()) }
    }
    if (!flat) buttons += pill("Cancel") { dialog.cancel() }
    buttons += pill(done) { finish() }.apply { isSelected = true }
    // The field keeps the keyboard when a button is tapped.
    for (b in buttons) { b.isFocusableInTouchMode = false; b.minWidth = dp(84) }
    dialog.panel.addView(LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        setPadding(dp(20), dp(4), dp(20), dp(18))
        if (!flat) orientation = LinearLayout.VERTICAL
        addView(field, if (flat) LinearLayout.LayoutParams(0, -2, 1f) else LinearLayout.LayoutParams(-1, -2))
        val line = if (flat) this else LinearLayout(context).apply { gravity = Gravity.END }.also { addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }) }
        for (b in buttons) line.addView(b, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
    }, LinearLayout.LayoutParams(-1, -2))
    dialog.keys = { k, _ -> if (k == KeyEvent.KEYCODE_BUTTON_START) { finish(); true } else false }
    @Suppress("DEPRECATION")
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    // The window gets the focus a moment after it appeared, and the keyboard only comes to a window that has it.
    field.viewTreeObserver.addOnWindowFocusChangeListener(ViewTreeObserver.OnWindowFocusChangeListener { on ->
        if (on) field.post { field.requestFocus(); keyboard.showSoftInput(field, 0) }
    })
    dialog.open(field) {}
    return dialog
}

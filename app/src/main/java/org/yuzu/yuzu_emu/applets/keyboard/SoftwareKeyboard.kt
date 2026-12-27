// SPDX-FileCopyrightText: yuzu Emulator Project, Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

@file:Suppress("PropertyName", "unused")
package org.yuzu.yuzu_emu.applets.keyboard

import android.view.KeyEvent
import org.yuzu.yuzu_emu.NativeLibrary
import kotlin.concurrent.thread

/** The console's on-screen keyboard: DualWield shows a text box instead. */
object SoftwareKeyboard {
    private const val OK = 0
    private const val CANCEL = 1

    private fun ask(c: KeyboardConfig): String? {
        val title = c.header_text?.ifBlank { null } ?: c.guide_text?.ifBlank { null } ?: "Enter text"
        return NativeLibrary.host?.askText(title, c.initial_text.orEmpty(), c.max_text_length, c.password_mode != 0, !c.disable_cancel_button)
    }

    @JvmStatic fun executeNormal(config: KeyboardConfig): KeyboardData {
        val text = ask(config) ?: return KeyboardData(CANCEL, "")
        return KeyboardData(OK, text)
    }

    /** The game keeps running while this kind is open, so it must not block. */
    @JvmStatic fun executeInline(config: KeyboardConfig) {
        thread {
            ask(config)?.let(NativeLibrary::submitInlineKeyboardText)
            NativeLibrary.submitInlineKeyboardInput(KeyEvent.KEYCODE_ENTER)
        }
    }

    /** Filled field by field from native code. */
    class KeyboardConfig {
        @JvmField var ok_text: String? = null
        @JvmField var header_text: String? = null
        @JvmField var sub_text: String? = null
        @JvmField var guide_text: String? = null
        @JvmField var initial_text: String? = null
        @JvmField var left_optional_symbol_key: Short = 0
        @JvmField var right_optional_symbol_key: Short = 0
        @JvmField var max_text_length = 0
        @JvmField var min_text_length = 0
        @JvmField var initial_cursor_position = 0
        @JvmField var type = 0
        @JvmField var password_mode = 0
        @JvmField var text_draw_type = 0
        @JvmField var key_disable_flags = 0
        @JvmField var use_blur_background = false
        @JvmField var enable_backspace_button = false
        @JvmField var enable_return_button = false
        @JvmField var disable_cancel_button = false
    }

    class KeyboardData(@JvmField var result: Int, @JvmField var text: String)
}

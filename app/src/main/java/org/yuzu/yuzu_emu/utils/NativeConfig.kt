// SPDX-FileCopyrightText: yuzu Emulator Project, Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

package org.yuzu.yuzu_emu.utils

object NativeConfig {
    external fun initializeGlobalConfig()
    external fun setBoolean(key: String, value: Boolean)
    /** Also for settings that are enumerations. */
    external fun setInt(key: String, value: Int)
}

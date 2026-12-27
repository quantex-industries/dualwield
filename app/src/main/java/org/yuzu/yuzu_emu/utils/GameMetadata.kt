// SPDX-FileCopyrightText: yuzu Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later
// The names and signatures here are looked up by the native library and must not change.

package org.yuzu.yuzu_emu.utils

/** Only [getIsValid] may be called for a file that is not known to be a game. */
object GameMetadata {
    external fun getIsValid(path: String): Boolean
    /** Decimal. */
    external fun getProgramId(path: String): String
    /** Of the game with its loaded update. */
    external fun getVersion(path: String, reload: Boolean): String
}

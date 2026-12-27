// SPDX-FileCopyrightText: yuzu Emulator Project, Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

package org.yuzu.yuzu_emu.features.input.model

class PlayerInput(var connected: Boolean, var buttons: Array<String>, var analogs: Array<String>, var motions: Array<String>,
    var vibrationEnabled: Boolean, var vibrationStrength: Int, var bodyColorLeft: Long, var bodyColorRight: Long,
    var buttonColorLeft: Long, var buttonColorRight: Long, var profileName: String, var useSystemVibrator: Boolean)

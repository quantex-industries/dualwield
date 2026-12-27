// SPDX-FileCopyrightText: yuzu Emulator Project, Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

package org.yuzu.yuzu_emu.overlay.model

class OverlayControlData(val id: String, var enabled: Boolean, var landscapePosition: Pair<Double, Double>,
    var portraitPosition: Pair<Double, Double>, var foldablePosition: Pair<Double, Double>, var individualScale: Float)

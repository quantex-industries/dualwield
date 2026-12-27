// SPDX-FileCopyrightText: yuzu Emulator Project, Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

@file:Suppress("unused")
package org.yuzu.yuzu_emu.model

class GameDir(val uriString: String, var deepScan: Boolean)

class Game(val title: String, val path: String, val programId: String, val developer: String, var version: String, val isHomebrew: Boolean)

class Patch(var enabled: Boolean, val name: String, val version: String, val type: Int, val programId: String, val titleId: String,
    val numericVersion: Long, val source: Int)

// SPDX-FileCopyrightText: yuzu Emulator Project, Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

package org.yuzu.yuzu_emu.disk_shader_cache

import org.yuzu.yuzu_emu.NativeLibrary

object DiskShaderCacheProgress {
    @JvmStatic fun loadProgress(stage: Int, progress: Int, max: Int) {
        if (stage == LoadCallbackStage.Build.ordinal) NativeLibrary.host?.shaders(progress, max)
    }

    enum class LoadCallbackStage { Prepare, Build, Complete }
}

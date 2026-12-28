// SPDX-FileCopyrightText: yuzu Emulator Project, Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

package org.yuzu.yuzu_emu

import android.view.Surface
import java.io.File

/** Which engine this process uses. Both have the same names inside, so only one can be loaded. Apart from [NativeLibrary], whose first use loads it. */
object EngineLibrary {
    const val SECOND = "eglantine"
    @Volatile var name = "yuzu-android"
}

object NativeLibrary {
    /** What the running game reports. Called from native threads. */
    interface Host {
        fun started()
        fun stopped(status: Int)
        fun failed(status: Int)
        fun nextProgram(index: Int)
        fun shaders(done: Int, total: Int)
        fun askText(title: String, initial: String, max: Int, password: Boolean, canCancel: Boolean): String?
    }

    @Volatile var host: Host? = null
    /** News of the room: a code and a player's name. Called from native threads. */
    @Volatile var netPlay: ((Int, String) -> Unit)? = null

    init {
        System.loadLibrary(EngineLibrary.name)
        if (EngineLibrary.name == EngineLibrary.SECOND) initJvm()
    }

    /** Only in the newer engine; the older one does this while it is loaded. */
    @JvmStatic private external fun initJvm()

    external fun setAppDirectory(directory: String)
    external fun initializeSystem(reload: Boolean)
    external fun initializeGpuDriver(hookLibDir: String?, customDriverDir: String?, customDriverName: String?, fileRedirectDir: String?)
    external fun reloadProfiles()
    external fun reloadKeys(): Boolean
    external fun areKeysPresent(): Boolean
    external fun isFirmwareAvailable(): Boolean
    external fun firmwareVersion(): String
    external fun addGameFolderFileToFilesystemProvider(path: String)
    external fun surfaceChanged(surface: Surface?)
    external fun surfaceDestroyed()
    /** Blocks until the game has ended. */
    external fun run(path: String?, programIndex: Int, frontendInitiated: Boolean)
    external fun pauseEmulation()
    external fun unpauseEmulation()
    external fun stopEmulation()
    /** System fps, game fps, frame time, speed. */
    external fun getPerfStats(): DoubleArray
    external fun submitInlineKeyboardText(text: String?)
    external fun submitInlineKeyboardInput(key_code: Int)
    /** Before a game starts: its network services look for the room only once. */
    external fun initMultiplayer()

    // DualWield hands over plain paths only, so these need no content resolver.
    @JvmStatic fun openContentUri(path: String?, openMode: String?): Int = -1
    @JvmStatic fun getSize(path: String?): Long = path?.let { File(it).length() } ?: 0
    @JvmStatic fun exists(path: String?): Boolean = path != null && File(path).exists()
    @JvmStatic fun isDirectory(path: String?): Boolean = path != null && File(path).isDirectory
    @JvmStatic fun getParentDirectory(path: String): String = File(path).parent ?: ""
    @JvmStatic fun getFilename(path: String): String = File(path).name
    @JvmStatic fun getFileExtension(path: String): String = File(path).extension
    @JvmStatic fun copyFileToStorage(source: String, destDir: String): Boolean =
        runCatching { File(source).copyTo(File(destDir, File(source).name), true) }.isSuccess

    @JvmStatic fun exitEmulationActivity(resultCode: Int) { host?.failed(resultCode) }
    @JvmStatic fun onEmulationStarted() { host?.started() }
    @JvmStatic fun onEmulationStopped(status: Int) { host?.stopped(status) }
    @JvmStatic fun onProgramChanged(programIndex: Int) { host?.nextProgram(programIndex) }
    /** Games do not get to open web pages. */
    @JvmStatic fun openExternalUrl(url: String) {}
    @JvmStatic fun addNetPlayMessage(type: Int, message: String) { netPlay?.invoke(type, message) }
    @JvmStatic fun clearChat() {}
}

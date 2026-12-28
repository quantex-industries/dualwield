package dev.dualwield.emu.net

import android.content.Context

/** libdwnet.so (folder net/). Only for the process ":net". */
internal object NetNative {
    @JvmStatic external fun start(app: Context, dir: String): Boolean
    @JvmStatic external fun stop()
    @JvmStatic external fun state(): String?
    @JvmStatic external fun command(json: String)
    @JvmStatic external fun chat(with: String, before: Long): String?
    /** Waits up to a second. */
    @JvmStatic external fun next(): String?
    @JvmStatic external fun game(channel: Int): Int
    @JvmStatic external fun networkChanged()
}

package dev.dualwield.emu

import android.app.Activity
import android.view.Surface

object Native {
    init { System.loadLibrary("dualwield") }

    /** paths: core, rom, systemDir, saveDir, sram, hookDir, driverDir, driverName. options: key, value, ... */
    external fun start(activity: Activity, system: Int, paths: Array<String>, options: Array<String>)
    external fun stop(timeoutMs: Int): Boolean
    external fun setSurface(index: Int, surface: Surface?)
    external fun setPaused(paused: Boolean)
    external fun setButton(id: Int, down: Boolean)
    external fun setAxis(axis: Int, value: Float)
    external fun touch(window: Int, x: Float, y: Float, action: Int): Boolean
    /** How one window shows both DS screens: see [DsLayout]. */
    external fun setDsLayout(layout: Int, corner: Int, size: Int)
    external fun setDisplay(filter: Int, integerScale: Boolean, swap: Boolean, fill: Boolean, exact: Boolean)
    external fun setFastForward(on: Boolean)
    external fun fps(): Float
    external fun reset()
    external fun saveState(path: String)
    external fun loadState(path: String)
    external fun setCheat(code: String, on: Boolean)
    external fun setOption(key: String, value: String)
    external fun options(): String
    external fun gpuName(): String
}

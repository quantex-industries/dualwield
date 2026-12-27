// SPDX-FileCopyrightText: yuzu Emulator Project, Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

package org.yuzu.yuzu_emu.features.input

@Suppress("FunctionName", "unused")
interface YuzuInputDevice {
    fun getName(): String
    fun getGUID(): String
    fun getPort(): Int
    fun getSupportsVibration(): Boolean
    fun vibrate(intensity: Float)
    fun getAxes(): Array<Int>
    fun hasKeys(keys: IntArray): BooleanArray
}

/** The engine sends the rumble of player 1 to this one, besides the real controller. */
class Rumble(private val on: (Float) -> Unit) : YuzuInputDevice {
    override fun getName() = "DualWield"
    override fun getGUID() = "00000000000000000000000000000000"
    override fun getPort() = 100
    override fun getSupportsVibration() = true
    override fun vibrate(intensity: Float) = on(intensity)
    override fun getAxes() = emptyArray<Int>()
    override fun hasKeys(keys: IntArray) = BooleanArray(keys.size)
}

object NativeInput {
    external fun registerController(device: Any)
    /** Buttons and sticks go in through the engine's virtual gamepad; DualWield does the mapping. */
    fun button(port: Int, id: Int, down: Boolean) = onOverlayButtonEventImpl(port, id, if (down) 1 else 0)
    fun stick(port: Int, id: Int, x: Float, y: Float) = onOverlayJoystickEventImpl(port, id, x, y)

    private external fun onOverlayButtonEventImpl(port: Int, buttonId: Int, action: Int)
    private external fun onOverlayJoystickEventImpl(port: Int, stickId: Int, xAxis: Float, yAxis: Float)
    external fun onTouchPressed(fingerId: Int, xAxis: Float, yAxis: Float)
    external fun onTouchMoved(fingerId: Int, xAxis: Float, yAxis: Float)
    external fun onTouchReleased(fingerId: Int)
}

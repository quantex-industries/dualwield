package dev.dualwield.emu

import android.hardware.display.DisplayManager
import android.view.Display

/** Android gives a recording a display of its own. */
const val CLIP_SCREEN = "DualWield clip"

/** Screens that can show something besides the main one. Without the recording, or the lower screen would move into the clip. */
fun DisplayManager.screens(): List<Display> = getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).filter { it.name != CLIP_SCREEN }

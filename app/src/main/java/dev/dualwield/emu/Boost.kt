package dev.dualwield.emu

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import java.io.File
import kotlin.concurrent.thread

/**
 * Tells Android whether the engine's threads keep up, so it can place them on faster cores and raise the clock.
 * The engine reports no work time per frame, so the hint is derived from the speed: above target while the game is slow.
 */
@TargetApi(31)
class Boost(private val c: Context, private val fps: () -> Float) {
    @Volatile private var stop = false

    fun start() = thread(name = "PerfHints", isDaemon = true) { runCatching { run() }.onFailure { Logs.add("Performance hints ended: $it") } }
    fun stop() { stop = true }

    private fun threads(): IntArray = File("/proc/self/task").listFiles().orEmpty().mapNotNull { t ->
        val name = runCatching { File(t, "comm").readText().trim() }.getOrNull() ?: return@mapNotNull null
        t.name.toInt().takeIf { NAMES.any(name::startsWith) || name == "GPU" }
    }.sorted().toIntArray()

    private fun run() {
        val m = c.getSystemService(PerformanceHintManager::class.java) ?: return
        var session: PerformanceHintManager.Session? = null
        var ids = IntArray(0)
        var tick = 0
        try {
            while (!stop) {
                // Games start threads later, too.
                if (tick % 600 == 0) threads().let { now ->
                    if (now.isNotEmpty() && !now.contentEquals(ids)) {
                        ids = now
                        session?.close()
                        session = runCatching { m.createHintSession(now, TARGET) }.getOrNull()
                        Logs.add(if (session != null) "Performance hints for ${now.size} threads" else "This device offers no performance hints")
                    }
                }
                tick++
                val s = session ?: if (ids.isEmpty() && tick < 6000) { Thread.sleep(16); continue } else return
                val f = fps()
                if (f <= 0f) { Thread.sleep(200); continue }
                val good = f >= 57f || f in 28.5f..30.5f
                s.reportActualWorkDuration(if (good) TARGET * 85 / 100 else TARGET * 125 / 100)
                Thread.sleep(16)
            }
        } finally { session?.close() }
    }

    companion object {
        private const val TARGET = 16_666_667L
        private val NAMES = listOf("CPUCore_", "VulkanWorker", "VulkanPresent")

        /** Heat explains a speed that falls over time. */
        fun heat(c: Context): String {
            val p = c.getSystemService(PowerManager::class.java)
            val room = if (Build.VERSION.SDK_INT >= 30) p.getThermalHeadroom(0) else Float.NaN
            return "thermal status ${p.currentThermalStatus}" + if (room.isNaN()) "" else ", heat %.2f of 1".format(room)
        }
    }
}

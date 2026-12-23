package com.anr.trace.block

import android.os.Process
import android.os.SystemClock
import com.anr.trace.DetectorScheduling

/** 状态由一个 anr-detector Looper 独占；普通检查只比较已有的入口时间。 */
internal class DetectorSchedulingBaseline(
    private val readCounters: () -> ProcStatReader.ThreadProcInfo? = { ProcStatReader.readScheduling(Process.myTid()) },
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
) {
    private var lastReadUptime = -1L
    private var counters: ProcStatReader.ThreadProcInfo? = null

    fun observe(postedAt: Long, dueAt: Long, enteredAt: Long): DetectorScheduling? {
        val late = enteredAt - dueAt >= LATE_THRESHOLD_MS
        if (!late && lastReadUptime >= 0 && enteredAt - lastReadUptime < BASELINE_INTERVAL_MS) return null

        val previousAt = lastReadUptime
        val previous = counters
        val observedAt = uptimeMillis()
        val current = readCounters()
        lastReadUptime = observedAt
        counters = current
        if (!late) return null

        val comparable = previous != null && current != null &&
            current.schedRunning >= previous.schedRunning && current.schedRunnableWait >= previous.schedRunnableWait
        return DetectorScheduling(
            postedUptime = postedAt, dueUptime = dueAt, enteredUptime = enteredAt,
            baselineUptime = previousAt.takeIf { previous != null },
            observedUptime = observedAt,
            deltaSchedRunningNs = if (comparable) current.schedRunning - previous.schedRunning else null,
            deltaSchedRunnableWaitNs = if (comparable) current.schedRunnableWait - previous.schedRunnableWait else null,
        )
    }

    private companion object {
        const val BASELINE_INTERVAL_MS = 30_000L
        const val LATE_THRESHOLD_MS = 5_000L
    }
}

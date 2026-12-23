package com.anr.trace.block

import android.os.Process
import android.os.SystemClock
import com.anr.trace.DetectorScheduling
import com.anr.trace.utils.AnrLog

/** 状态由一个 anr-detector Looper 独占；普通检查只比较已有的入口时间。 */
internal class DetectorSchedulingBaseline(
    private val readDetector: () -> ProcStatReader.ThreadProcInfo? = { ProcStatReader.readScheduling(Process.myTid()) },
    private val readMain: () -> ProcStatReader.ThreadProcInfo? = { ProcStatReader.readScheduling(Process.myPid()) },
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
    private val log: (String) -> Unit = AnrLog::v,
) {
    private data class Reading(
        val uptime: Long,
        val detector: ProcStatReader.ThreadProcInfo?,
        val main: ProcStatReader.ThreadProcInfo?,
    )

    private data class Delta(val runningNs: Long, val runnableWaitNs: Long)

    private var baseline: Reading? = null

    fun observe(postedAt: Long, dueAt: Long, enteredAt: Long): DetectorScheduling? {
        val previous = baseline
        val lateMs = enteredAt - dueAt
        if (lateMs < LATE_THRESHOLD_MS) {
            if (previous == null || enteredAt - previous.uptime >= BASELINE_INTERVAL_MS) {
                val current = read()
                baseline = current
                val reason = if (previous == null) "initial" else "periodic"
                log(
                    "schedBaseline reason=$reason lateMs=$lateMs observedUptime=${current.uptime} " +
                        "intervalMs=${previous?.let { current.uptime - it.uptime }} " +
                        "detectorRunningNs=${current.detector?.schedRunning} detectorWaitNs=${current.detector?.schedRunnableWait} " +
                        "mainRunningNs=${current.main?.schedRunning} mainWaitNs=${current.main?.schedRunnableWait}",
                )
            }
            return null
        }

        // 每次迟到都采样，使用更新前的读数计算两个线程各自的增量。
        val current = read()
        baseline = current
        val detectorDelta = delta(previous?.detector, current.detector)
        val mainDelta = delta(previous?.main, current.main)
        log(
            "schedBaseline reason=late lateMs=$lateMs observedUptime=${current.uptime} " +
                "intervalMs=${previous?.let { current.uptime - it.uptime }} " +
                "postedUptime=$postedAt dueUptime=$dueAt enteredUptime=$enteredAt " +
                "detectorDeltaRunningNs=${detectorDelta?.runningNs} detectorDeltaWaitNs=${detectorDelta?.runnableWaitNs} " +
                "mainDeltaRunningNs=${mainDelta?.runningNs} mainDeltaWaitNs=${mainDelta?.runnableWaitNs}",
        )
        return DetectorScheduling(
            postedUptime = postedAt,
            dueUptime = dueAt,
            enteredUptime = enteredAt,
            baselineUptime = previous?.takeIf { it.detector != null || it.main != null }?.uptime,
            observedUptime = current.uptime,
            deltaSchedRunningNs = detectorDelta?.runningNs,
            deltaSchedRunnableWaitNs = detectorDelta?.runnableWaitNs,
            mainThreadDeltaSchedRunningNs = mainDelta?.runningNs,
            mainThreadDeltaSchedRunnableWaitNs = mainDelta?.runnableWaitNs,
        )
    }

    private fun read() = Reading(uptimeMillis(), readDetector(), readMain())

    private fun delta(previous: ProcStatReader.ThreadProcInfo?, current: ProcStatReader.ThreadProcInfo?): Delta? {
        if (previous == null || current == null) return null
        val running = current.schedRunning - previous.schedRunning
        val waiting = current.schedRunnableWait - previous.schedRunnableWait
        if (running < 0 || waiting < 0) return null
        return Delta(running, waiting)
    }

    private companion object {
        const val BASELINE_INTERVAL_MS = 30_000L
        const val LATE_THRESHOLD_MS = 5_000L
    }
}

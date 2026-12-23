package com.anr.trace.block

import android.os.Process
import android.os.SystemClock
import com.anr.trace.DetectorScheduling
import com.anr.trace.SchedulingBaselineSample
import com.anr.trace.timeline.RingBuffer

/** 状态由一个 anr-detector Looper 独占；普通检查只比较已有的入口时间。 */
internal class DetectorSchedulingBaseline(
    private val readDetector: () -> ProcStatReader.ThreadProcInfo? = { ProcStatReader.readScheduling(Process.myTid()) },
    private val readMain: () -> ProcStatReader.ThreadProcInfo? = { ProcStatReader.readScheduling(Process.myPid()) },
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
    private val readDetectorContext: () -> ProcStatReader.SchedulingContext = {
        ProcStatReader.readSchedulingContext(Process.myTid())
    },
) {
    private data class Reading(
        val uptime: Long,
        val detector: ProcStatReader.ThreadProcInfo?,
        val main: ProcStatReader.ThreadProcInfo?,
    )

    private data class Delta(val runningNs: Long, val runnableWaitNs: Long)

    private var baseline: Reading? = null

    // 迟到读数仍更新增量起点，但不挤掉迟到前的正常采样。
    private val history = RingBuffer<SchedulingBaselineSample>(capacity = 3)

    fun observe(dueAt: Long, enteredAt: Long, hasBlock: Boolean = true): DetectorScheduling? {
        val previous = baseline
        val lateMs = enteredAt - dueAt
        if (lateMs < LATE_THRESHOLD_MS) {
            if (previous == null || enteredAt - previous.uptime >= BASELINE_INTERVAL_MS) {
                val current = read()
                baseline = current
                history.write(
                    SchedulingBaselineSample(
                        observedUptime = current.uptime,
                        lateMs = lateMs,
                        detectorRunningNs = current.detector?.schedRunning,
                        detectorWaitNs = current.detector?.schedRunnableWait,
                        mainRunningNs = current.main?.schedRunning,
                        mainWaitNs = current.main?.schedRunnableWait,
                    ),
                )
            }
            return null
        }

        // 每次迟到都刷新增量起点，只有关联 BLOCK 时才额外读取检测线程的调度信息。
        val current = read()
        baseline = current
        if (!hasBlock) return null

        val context = readDetectorContext()
        val detectorDelta = delta(previous?.detector, current.detector)
        val mainDelta = delta(previous?.main, current.main)
        return DetectorScheduling(
            lateMs = lateMs,
            baselineUptime = previous?.takeIf { it.detector != null || it.main != null }?.uptime,
            observedUptime = current.uptime,
            deltaSchedRunningNs = detectorDelta?.runningNs,
            deltaSchedRunnableWaitNs = detectorDelta?.runnableWaitNs,
            mainThreadDeltaSchedRunningNs = mainDelta?.runningNs,
            mainThreadDeltaSchedRunnableWaitNs = mainDelta?.runnableWaitNs,
            baselineHistory = history.snapshot().ifEmpty { null },
            detectorNice = context.nice,
            detectorCgroup = context.cgroup,
            detectorCpusAllowed = context.cpusAllowed,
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
        const val BASELINE_INTERVAL_MS = 10_000L
        const val LATE_THRESHOLD_MS = 5_000L
    }
}

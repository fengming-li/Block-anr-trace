package com.anr.trace.block

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.anr.trace.QueueDelayEvidence
import com.anr.trace.utils.AnrLog

/** 主线程确认探针已执行。只有检测线程的超时检查可以触发采样。 */
internal class MainQueueDelayProbe(
    detectorLooper: Looper,
    private val thresholdMs: Long,
    private val onDelay: (QueueDelayEvidence) -> Unit,
) {
    // 使用普通同步 Handler，与业务消息一样受主队列同步屏障影响。
    private val main = Handler(Looper.getMainLooper())
    // 使用独立的 Handler，使 stop() 可以只撤销探针的回调。
    private val worker = Handler(detectorLooper)
    private var cycle = QueueProbeCycle(thresholdMs)
    @Volatile private var active = false

    @Synchronized
    fun start() {
        if (active) return
        cycle = QueueProbeCycle(thresholdMs)
        active = true
        worker.post(::tick)
    }

    private fun tick() {
        val evidence = scheduleNext() ?: return
        if (!active) return
        runCatching { onDelay(evidence) }.onFailure {
            AnrLog.v("queue delay capture failed: ${it.javaClass.simpleName}")
        }
    }

    @Synchronized
    private fun scheduleNext(): QueueDelayEvidence? {
        if (!active) return null
        val evidence = cycle.observe(SystemClock.uptimeMillis())
        cycle.current?.let { if (!it.delivered) main.removeCallbacks(it) }
        val scheduled = SystemClock.uptimeMillis()
        if (main.postAtTime(cycle.next(scheduled), scheduled)) {
            // 下一次检查从本次实际投递起算。检测线程晚醒时只发一条，不补发错过的轮次。
            val deadline = scheduled + thresholdMs.coerceAtMost(Long.MAX_VALUE - scheduled)
            worker.postAtTime(::tick, deadline)
        }
        return evidence
    }

    @Synchronized
    fun stop() {
        active = false
        main.removeCallbacksAndMessages(null)
        worker.removeCallbacksAndMessages(null)
    }
}

/** 周期状态只在检测线程推进；主线程只标记自己收到的那一条探针。 */
internal class QueueProbeCycle(private val thresholdMs: Long) {
    class Probe(val scheduled: Long) : Runnable {
        @Volatile var delivered = false
            private set

        override fun run() { delivered = true }
    }

    var current: Probe? = null
        private set
    private var reported = false

    fun next(scheduled: Long): Probe = Probe(scheduled).also { current = it }

    fun observe(now: Long): QueueDelayEvidence? {
        val previous = current ?: return null
        if (previous.delivered) {
            reported = false
            return null
        }
        val delay = now - previous.scheduled
        if (reported || delay < thresholdMs) return null
        reported = true
        return QueueDelayEvidence(previous.scheduled, now, thresholdMs, delay)
    }
}

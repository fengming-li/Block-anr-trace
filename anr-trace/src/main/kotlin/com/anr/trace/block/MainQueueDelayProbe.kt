package com.anr.trace.block

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.anr.trace.QueueDelayEvidence
import com.anr.trace.utils.AnrLog
import java.util.concurrent.atomic.AtomicBoolean

/** 主线程确认探针已执行。只有检测线程的超时检查可以触发采样。 */
internal class MainQueueDelayProbe(
    detectorLooper: Looper,
    private val intervalMs: Long,
    private val thresholdMs: Long,
    private val onDelay: (QueueDelayEvidence) -> Unit,
) {
    // 使用普通同步 Handler，与业务消息一样受主队列同步屏障影响。
    private val main = Handler(Looper.getMainLooper())
    // 使用独立的 Handler，使 stop() 可以只撤销探针的回调。
    private val worker = Handler(detectorLooper)
    @Volatile private var active = false

    fun start() {
        active = true
        worker.post(::sendProbe)
    }

    @Synchronized
    private fun sendProbe() {
        if (!active) return
        val scheduled = SystemClock.uptimeMillis()
        val probe = PendingQueueProbe(scheduled, thresholdMs)
        val timeout = Runnable { observe(probe) }
        val sent = main.postAtTime({
            probe.acknowledge()
            if (active) worker.post {
                worker.removeCallbacks(timeout)
                if (active) worker.postAtTime(::sendProbe, deadline(scheduled, intervalMs))
            }
        }, scheduled)
        if (sent) worker.postAtTime(timeout, deadline(scheduled, thresholdMs))
    }

    private fun deadline(start: Long, delay: Long): Long = start + delay.coerceAtMost(Long.MAX_VALUE - start)

    private fun observe(probe: PendingQueueProbe) {
        if (!active) return
        val evidence = probe.observe(SystemClock.uptimeMillis()) ?: return
        runCatching { onDelay(evidence) }.onFailure {
            AnrLog.v("queue delay capture failed: ${it.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun stop() {
        active = false
        main.removeCallbacksAndMessages(null)
        worker.removeCallbacksAndMessages(null)
    }
}

internal class PendingQueueProbe(private val scheduled: Long, private val thresholdMs: Long) {
    // 主线程回执或检测线程超时，先到的一方结束本轮判定。
    private val pending = AtomicBoolean(true)

    fun acknowledge() {
        pending.set(false)
    }

    fun observe(now: Long): QueueDelayEvidence? {
        val delay = now - scheduled
        if (delay < thresholdMs || !pending.compareAndSet(true, false)) return null
        return QueueDelayEvidence(scheduled, now, thresholdMs, delay)
    }
}

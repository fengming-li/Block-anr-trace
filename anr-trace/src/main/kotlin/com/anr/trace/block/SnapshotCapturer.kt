package com.anr.trace.block

import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.AnrSnapshot
import com.anr.trace.SnapshotReason
import com.anr.trace.ThreadSnapshot
import com.anr.trace.stack.BlockStackBuffer
import com.anr.trace.stack.StackTraceFrames
import com.anr.trace.timeline.MainThreadTimeline
import com.anr.trace.timeline.QueueDumper

/** 只抓主线程 Java 栈，调度状态通过主线程 TID（即进程 PID）读取。 */
internal class ThreadDumper(
    private val mainThread: Thread = Looper.getMainLooper().thread,
    private val pid: Int = Process.myPid(),
    private val readProc: (Int) -> ProcStatReader.ThreadProcInfo = ProcStatReader::read,
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
    private val wallTimeMillis: () -> Long = System::currentTimeMillis,
) {
    fun dumpMainThread(boundMessageId: Long = 0L): ThreadSnapshot {
        val proc = readProc(pid)
        // 时间跟随实际 Java 栈采样，不能由完整快照起点或批次落盘时间替代补抓时刻。
        val captureUptime = uptimeMillis()
        val captureWallTime = wallTimeMillis()
        val stack = mainThread.stackTrace
        return ThreadSnapshot(
            tid = pid,
            name = mainThread.name,
            javaState = mainThread.state.name,
            procState = proc.state,
            schedRunning = proc.schedRunning,
            schedRunnableWait = proc.schedRunnableWait,
            stack = StackTraceFrames.toSnapshotStack(stack),
            boundMessageId = boundMessageId,
            captureUptime = captureUptime,
            captureWallTime = captureWallTime,
        )
    }

    /**
     * 完整快照复用全量结果中的主线程栈，再单独补充其内核调度信息。
     * 暂不处理多线程抓栈逻辑.
     */
    fun dumpAllThreads(limit: Int, boundMessageId: Long = 0L): List<ThreadSnapshot> {
        return listOf()
    }
}

internal object PendingQueueCapturePolicy {
    fun shouldCapture(reason: SnapshotReason): Boolean =
        reason == SnapshotReason.ANR || reason == SnapshotReason.QUEUE_DELAY
}

internal class SnapshotCapturer(
    private val config: AnrMonitorConfig,
    private val timeline: MainThreadTimeline,
    private val threadDumper: ThreadDumper = ThreadDumper(),
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
) {
    fun capture(reason: SnapshotReason, samples: BlockStackBuffer,
                timeoutDueUptime: Long? = null, timeoutEnteredUptime: Long? = null): AnrSnapshot {
        val startedAt = uptimeMillis()
        // 抓栈本身可能耗时，墙钟必须与完整快照起点一起读取，避免两个时钟错位。
        val startedWallTime = System.currentTimeMillis()
        // 首采与补抓共用同一字典，避免为首帧构造线程列表再复制、清空快照。
        samples.add(captureMainStackOnly(), timeoutDueUptime, timeoutEnteredUptime)
        return AnrSnapshot(
            reason = reason,
            captureUptime = startedAt,
            captureWallTime = startedWallTime,
            currentMessage = timeline.currentMessage(startedAt),
            messages = timeline.snapshotMessages(),
            pendingQueue = if (PendingQueueCapturePolicy.shouldCapture(reason)) {
                QueueDumper.dump(config.maxPendingQueueItems)
            } else {
                emptyList()
            },
            captureCostMs = uptimeMillis() - startedAt,
        )
    }

    /** 首采和补抓只取主线程栈，用于对比卡死是否停在同一处。 */
    fun captureMainStackOnly(): ThreadSnapshot =
        threadDumper.dumpMainThread(timeline.boundMessageIdForCapture())
}

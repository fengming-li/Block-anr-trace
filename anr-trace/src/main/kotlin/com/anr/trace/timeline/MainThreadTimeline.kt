package com.anr.trace.timeline

import android.os.SystemClock
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.CurrentMessage
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType

/**
 * 主线程消息时间线。常态持续记录，不是等卡住才开始收集。
 *
 * 性能约束（主线程热路径，必须守住）：
 * - 每条消息保存 Printer 原始字符串引用和 wall 时钟读数；仅扫描 ActivityThread.H target 与末尾 what，
 *   不创建子串、不解析 callback，也不拼接字符串。
 * - 慢消息和组件消息保留原始 [MessageEvent.msg]；普通短消息仍按窗口聚合，避免每条消息都分配事件对象。
 * - 主线程 CPU 时间只在生成记录时滚动采样，不在每条消息的开始和结束边界读取。
 *
 * 时间语义：
 * - CPU 从上一条记录滚动采样，SLOW/COMPONENT 的 CPU 估算值上限为消息自身耗时。
 * - 超过阈值的 IDLE 单独记录，并把前一窗口的 wall 截止到上一条消息结束，避免长休眠稀释 CPU 占比。
 * - SLOW/COMPONENT 的 wallDuration 保留该消息自身的准确执行耗时。
 */
internal class MainThreadTimeline(
    private val config: AnrMonitorConfig,
    private val threadCpuTimeMillis: () -> Long = { SystemClock.currentThreadTimeMillis() },
) {

    private companion object {
        const val CPU_TIME_UNSET = Long.MIN_VALUE
        const val CPU_DURATION_UNKNOWN = -1L
    }

    private data class RecordInterval(
        val startUptime: Long,
        val cpuDuration: Long,
        val wallDuration: Long,
    )

    private val messages = RingBuffer<MessageEvent>(config.messageCapacity)

    // 当前消息信息由主线程写、快照线程读；使用 volatile 保证可见性。
    //用来跟踪每条消息的的起始时间.
    @Volatile
    private var currentStartUptime: Long = 0L

    @Volatile
    private var currentMsg: String? = null

    /** 当前消息是否为 ActivityThread.H 分发的应用组件消息；仅由主线程读写。 */
    private var currentIsComponent: Boolean = false

    /** 当前消息的卡顿目标时刻；0 表示主线程没有 Printer 消息正在执行。 */
    @Volatile
    var stuckTargetUptime: Long = 0L
        private set

    /** 当前消息的分发序号，用于把耗时记录与卡顿期间抓到的栈关联。 */
    @Volatile
    var currentMessageId: Long = 0L
        private set

    private var messageDispatchCounter: Long = 0L

    /** 上一条有效消息结束时刻；用于在下一条消息开始前计算主线程消息调度空档。 */
    private var lastDispatchEndUptime: Long = 0L

    // 短消息窗口仅由主线程写；快照线程允许读取到近似值，避免主线程加锁。
    @Volatile
    private var windowStart: Long = 0L

    @Volatile
    private var windowEndUptime: Long = 0L

    @Volatile
    private var windowMsgCount: Int = 0

    /** 只保留首条短消息的 Printer 原文引用，快照和窗口落盘共用。 */
    @Volatile
    private var windowFirstMsg: String? = null

    /** 上一条已生成记录对应的 CPU 时钟读数；只在主线程访问。 */
    private var lastRecordCpuTime: Long = CPU_TIME_UNSET

    /** 与 CPU 基线同时更新的 uptime；快照线程用它构造尚未关闭的窗口。 */
    @Volatile
    private var lastRecordUptime: Long = 0L

    /**
     * Printer 开始回调：
     * 1. 先建立记录基线
     * 2. 补记消息间 Idle
     * 3. 保存当前消息的 wall 起点
     *
     * */
    fun onDispatchStart(msg: String, startUptime: Long) {
        ensureRecordBaseline(startUptime)
        recordIdleBeforeDispatch(startUptime)
        currentMsg = msg
        currentIsComponent = ComponentMessageResolver.isComponentDispatch(msg)
        messageDispatchCounter++
        currentMessageId = messageDispatchCounter
        // startUptime 最后发布，确保快照线程看到非 0 起点时，其余当前消息字段已完成写入。
        currentStartUptime = startUptime
        // 检测线程到期后读取最新目标并自行对齐，避免每条消息都操作检测队列。
        stuckTargetUptime = startUptime + config.stuckThresholdMs
    }

    /**
     * Printer 结束回调：
     * 1. 逐消息计算自身耗时
     * 2. 并在需要生成记录时才读取主线程 CPU 时钟。
     * */
    fun onDispatchEnd(endUptime: Long) {
        val messageStartUptime = currentStartUptime
        if (messageStartUptime == 0L) return
        val wallDuration = (endUptime - messageStartUptime).coerceAtLeast(0L)

        val eventType = when {
            currentIsComponent -> MessageEventType.COMPONENT
            wallDuration >= config.slowMessageThresholdMs -> MessageEventType.SLOW
            else -> null
        }
        if (eventType != null) {
            // 未逐消息读取 CPU 起点，无法拆分出前序窗口的 CPU，标记为未知。
            val interval = sampleRecordInterval(endUptime)
            flushWindow(
                startUptime = interval.startUptime,
                cpuDuration = CPU_DURATION_UNKNOWN,
                wallDuration = (messageStartUptime - interval.startUptime).coerceAtLeast(0L),
            )
            recordIndividual(eventType, messageStartUptime, wallDuration, interval.cpuDuration)
        } else {
            accumulate(messageStartUptime, endUptime)
        }
        currentStartUptime = 0L
        currentMsg = null
        currentIsComponent = false
        stuckTargetUptime = 0L
        lastDispatchEndUptime = endUptime
    }

    private fun recordIdleBeforeDispatch(startUptime: Long) {
        val previousEndUptime = lastDispatchEndUptime
        if (previousEndUptime == 0L) return
        // 一个结束边界只与紧随其后的一个开始边界配对，避免异常重复开始产生重叠 Idle。
        lastDispatchEndUptime = 0L
        val idleDuration = startUptime - previousEndUptime
        if (idleDuration < config.idleThresholdMs) return

        // 当前线程在长休眠期间不增加 CPU；
        // 推进 CPU 与 uptime 基线。
        val interval = sampleRecordInterval(startUptime)
        // 前一窗口的 wall 只截止到上一条消息结束
        flushWindow(
            startUptime = interval.startUptime,
            cpuDuration = interval.cpuDuration,
            wallDuration = (previousEndUptime - interval.startUptime).coerceAtLeast(0L),
        )
        //这个是IDLE消息的时间
        messages.write(
            MessageEvent(
                seq = messages.nextSeq,
                type = MessageEventType.IDLE,
                startUptime = previousEndUptime,
                messageId = -2L,
                count = 0,
                cpuDuration = 0L,
                wallDuration = idleDuration,
                msg = null,
            )
        )
    }

    private fun recordIndividual(
        type: MessageEventType,
        startUptime: Long,
        wallDuration: Long,
        cpuDuration: Long,
    ) {
        messages.write(
            MessageEvent(
                seq = messages.nextSeq,
                type = type,
                // 滚动采样起点可能早于本次分发，回放和信号关联需要真实的消息起点。
                startUptime = startUptime,
                messageId = currentMessageId,
                count = 1,
                // 滚动增量可能包含前序消息的 CPU，只限制本条记录的估算值，保留原始采样基线。
                cpuDuration = cpuDuration.coerceAtMost(wallDuration),
                wallDuration = wallDuration,
                // 无论 SLOW 还是 COMPONENT 都只落原始 Printer 内容，不扩展 target/what/callback 字段。
                msg = currentMsg,
            )
        )
    }

    private fun accumulate(startUptime: Long, endUptime: Long) {
        if (windowMsgCount == 0) {
            windowStart = startUptime
            windowFirstMsg = currentMsg
        }
        windowMsgCount++
        windowEndUptime = endUptime

        if (endUptime - windowStart >= config.aggregateWindowMs) {
            val interval = sampleRecordInterval(endUptime)
            flushWindow(
                startUptime = interval.startUptime,
                cpuDuration = interval.cpuDuration,
                wallDuration = interval.wallDuration,
            )
        }
    }

    private fun flushWindow(
        startUptime: Long,
        cpuDuration: Long,
        wallDuration: Long,
    ) {
        if (windowMsgCount == 0) return
        messages.write(
            MessageEvent(
                seq = messages.nextSeq,
                type = MessageEventType.WINDOW,
                startUptime = startUptime,
                messageId = -1L,
                count = windowMsgCount,
                // 遇到 IDLE 时 CPU 采样晚于窗口终点，只限制上限以保留未知值 -1。
                cpuDuration = cpuDuration.coerceAtMost(wallDuration),
                wallDuration = wallDuration,
                msg = windowFirstMsg,
            )
        )
        windowMsgCount = 0
        windowFirstMsg = null
        windowEndUptime = 0L
    }

    /** 首条消息开始时建立 CPU 与 uptime 基线；普通短消息的边界不再读取 CPU 时钟。 */
    private fun ensureRecordBaseline(startUptime: Long) {
        if (lastRecordCpuTime == CPU_TIME_UNSET) {
            //保存主线程当前累计 CPU 时间，这个是一个比较高的耗时行为。
            lastRecordCpuTime = threadCpuTimeMillis()
            lastRecordUptime = startUptime
        }
    }

    /** 取得上一条记录至当前记录的同区间 CPU/wall，并推进两种时钟基线。 */
    private fun sampleRecordInterval(endUptime: Long): RecordInterval {
        val nowCpu = threadCpuTimeMillis()
        val previousCpu = lastRecordCpuTime
        val intervalStartUptime = lastRecordUptime
        lastRecordCpuTime = nowCpu
        lastRecordUptime = endUptime
        return RecordInterval(
            startUptime = intervalStartUptime,
            cpuDuration = if (previousCpu == CPU_TIME_UNSET) {
                0L
            } else {
                (nowCpu - previousCpu).coerceAtLeast(0L)
            },
            wallDuration = (endUptime - intervalStartUptime).coerceAtLeast(0L),
        )
    }

    /** 快照包含已经落入环形缓冲的事件和当前尚未关闭的短消息窗口。 */
    fun snapshotMessages(): List<MessageEvent> {
        val written = messages.snapshot()
        if (windowMsgCount == 0) return written
        val pending = pendingWindow() ?: return written
        return written + pending
    }

    private fun pendingWindow(): MessageEvent? {
        if (windowMsgCount == 0) return null
        val intervalStartUptime = lastRecordUptime
        return MessageEvent(
            seq = messages.nextSeq,
            type = MessageEventType.WINDOW,
            startUptime = intervalStartUptime,
            messageId = 0L,
            count = windowMsgCount,
            // 尚未生成的窗口不能从快照线程读取主线程 CPU 时钟，明确标记为未知。
            cpuDuration = CPU_DURATION_UNKNOWN,
            wallDuration = (windowEndUptime - intervalStartUptime).coerceAtLeast(0L),
            msg = windowFirstMsg,
        )
    }

    /** 只在信号检测线程查询。Worker 可能延迟到下一条消息，不能用查询时的 B 关联信号时的 A。 */
    fun messageIdAtSignal(receivedUptime: Long): Long {
        if (receivedUptime <= 0L) return 0L
        val id = boundMessageIdForCapture()
        val start = currentStartUptime
        if (id > 0L && start in 1L..receivedUptime && id == boundMessageIdForCapture()) return id
        // 分发结束时刻不属于该消息，避免相邻消息在交界处同时命中。
        return messages.snapshot().lastOrNull { event ->
            event.messageId > 0L && receivedUptime >= event.startUptime &&
                receivedUptime < event.startUptime + event.wallDuration
        }?.messageId ?: 0L
    }

    fun boundMessageIdForCapture(): Long =
        if (stuckTargetUptime != 0L) currentMessageId else 0L

    /** 当前消息只暴露原始 Printer 内容；墙钟执行时长在快照时现算。 */
    fun currentMessage(nowUptime: Long = SystemClock.uptimeMillis()): CurrentMessage? {
        val startUptime = currentStartUptime
        if (startUptime == 0L) return null
        return CurrentMessage(
            startUptime = startUptime,
            elapsed = (nowUptime - startUptime).coerceAtLeast(0L),
            msg = currentMsg,
            messageId = currentMessageId,
        )
    }
}

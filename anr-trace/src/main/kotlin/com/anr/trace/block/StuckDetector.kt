package com.anr.trace.block

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.AnrSnapshot
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.anr.trace.CurrentMessage
import com.anr.trace.DetectorScheduling
import com.anr.trace.EventMeta
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType
import com.anr.trace.QueueDelayEvidence
import com.anr.trace.SnapshotReason
import com.anr.trace.ThreadSnapshot
import com.anr.trace.anr.SignalAnrDetector
import com.anr.trace.report.AnrReportIds
import com.anr.trace.stack.BlockStackBuffer
import com.anr.trace.timeline.MainThreadTimeline
import com.anr.trace.utils.AnrLog
import com.anr.trace.utils.InFlightSlot
import com.anr.trace.utils.ProcessNameProvider
import java.util.UUID

/**
 * Printer 消息卡顿采集器。
 *
 * 本类在消息执行超过阈值时尽早抓栈、保留 messageId 与时间线上下文，普通卡顿事件为
 * [AnrState.BLOCK]。它不查询 NOT_RESPONDING，也绝不因持续时间长而确认真实 ANR；真实 ANR
 * 由 [SignalAnrDetector] 独立确认并保存系统报告，再交给本线程收口匹配消息的 BLOCK。
 *
 * 主线程只发布消息目标，不投递通知；检测线程到期后读取最新目标并自行对齐，空闲时继续低频检查。
 * 调度分为两个阶段：消息对齐 [MainThreadTimeline.stuckTargetUptime] 检查；同一消息超过
 * 阈值进入 SUSPECT 后，按 [ProgressiveStackSampling] 共用同一节拍补抓并检查恢复。
 */
internal class StuckDetector(
    private val reportIds: AnrReportIds,
    private val context: Context,
    private val config: AnrMonitorConfig,
    private val timeline: MainThreadTimeline,
    private val capturer: SnapshotCapturer,
    private val foregroundProvider: () -> Boolean,
    private val sceneProvider: () -> String?,
    private val metaProvider: () -> EventMeta,
    private val onEvent: (AnrEvent) -> Unit,
    private val onConfirmedBlock: (AnrEvent) -> Unit,
) {

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var queueProbe: MainQueueDelayProbe? = null
    // 保存当前排队任务的绝对截止点，不记录每轮检查历史。
    @Volatile private var timeoutDueUptime = 0L
    private lateinit var schedulingBaseline: DetectorSchedulingBaseline

    @Volatile
    private var running: Boolean = false

    /** 以下状态只允许 anr-detector Looper 线程读写，不需要 volatile、锁或 CAS。 */
    internal class SuspectState(
        val eventId: String,
        val messageId: Long,
        val snapshot: AnrSnapshot,
        val samples: BlockStackBuffer,
    ) {
        var detectorScheduling: DetectorScheduling? = null
        var supplementalSampleCount: Int = 0
            private set
        private var estimatedElapsed = snapshot.currentMessage?.elapsed ?: 0L

        /** 每次补采只维护一个耗时估值，不复制首采快照。 */
        fun addSupplementalSample(stack: ThreadSnapshot, dueAt: Long, enteredAt: Long) {
            if (stack.boundMessageId != messageId) return
            samples.add(stack, dueAt, enteredAt)
            // 重复栈也计入采样上限。
            supplementalSampleCount++
            val current = snapshot.currentMessage ?: return
            val time = stack.captureUptime ?: return
            if (current.messageId == messageId && current.startUptime >= 0L && time >= current.startUptime) {
                estimatedElapsed = maxOf(estimatedElapsed, time - current.startUptime)
            }
        }

        fun finish(recoveredMessages: List<MessageEvent>?): AnrSnapshot =
            BlockSnapshotMerger.merge(snapshot, samples, recoveredMessages, estimatedElapsed)
    }

    private var suspectState: SuspectState? = null
    private val completionGate = BlockCompletionGate()

    /** 请求槽同时表示待采集或采集中，避免无完成回调时重复信号堆积全量任务。 */
    private class PendingAnr(
        val messageId: Long,
        val event: AnrEvent,
    )
    private val pendingAnr = InFlightSlot<PendingAnr>()

    private val timeoutCommand = Runnable {
        handleTimeout(scheduled = true)
    }

    /**
     * 启动的时候做卡顿循环
     */
    fun start() {
        if (thread != null) return
        running = true
        schedulingBaseline = DetectorSchedulingBaseline()
        val worker = HandlerThread("anr-detector").apply {
            isDaemon = true
            start()
        }
        thread = worker
        handler = Handler(worker.looper)
        scheduleTimeoutAt(SystemClock.uptimeMillis())
        if (config.queueDelayThresholdMs > 0) {
            queueProbe = MainQueueDelayProbe(
                worker.looper, config.queueDelayThresholdMs,
                onDelay = ::captureQueueDelay,
            )
            queueProbe?.start()
        }
    }

    /** 检测线程为探针单独取一次现场，与执行超时的 suspect 状态和信号关联 ID 独立。 */
    private fun captureQueueDelay(evidence: QueueDelayEvidence) {
        if (!running) return
        val samples = BlockStackBuffer()
        val captured = capturer.capture(SnapshotReason.QUEUE_DELAY, samples)
        val event = AnrEvent(
            eventId = UUID.randomUUID().toString(),
            processName = ProcessNameProvider.current(context),
            state = AnrState.BLOCK,
            confirmSource = ConfirmSource.NONE,
            queueDelay = evidence,
            scene = sceneProvider(),
            foreground = foregroundProvider(),
            snapshots = listOf(samples.snapshot(captured)),
            meta = metaProvider(),
            createdWallTime = captured.captureWallTime,
        )
        if (running) onEvent(event)
    }

    private fun handleTimeout(scheduled: Boolean) {
        val enteredAt = SystemClock.uptimeMillis()
        val dueAt = timeoutDueUptime
        val request = pendingAnr.current
        var nextCheckUptime = 0L
        runStuckCheck(
            isRunning = { running },
            executeAction = {
                val currentMessageId = timeline.boundMessageIdForCapture()
                val decision = StuckCheckPolicy.decide(
                    nowUptime = enteredAt,
                    currentMessageId = currentMessageId,
                    currentTargetUptime = timeline.stuckTargetUptime,
                    suspectMessageId = suspectState?.messageId ?: 0L,
                    suspectStackIntervalMs = config.suspectStackIntervalMs,
                    stuckThresholdMs = config.stuckThresholdMs,
                    hasPendingAnr = request != null,
                    currentMessageCompleted = completionGate.isCompleted(currentMessageId),
                )
                nextCheckUptime = decision.nextCheckUptime
                // 首采或补抓优先占用现场时间；检测线程的 /proc 读取有自己的观测时刻。
                when (decision.action) {
                    StuckCheckAction.ENTER_SUSPECT -> enterSuspect(currentMessageId, dueAt, enteredAt)
                    StuckCheckAction.SAMPLE_SUSPECT -> sampleSuspectStack(currentMessageId, dueAt, enteredAt)
                    else -> Unit
                }
                if (scheduled) {
                    schedulingBaseline.observe(dueAt, enteredAt, hasBlock = suspectState != null)?.let {
                        suspectState?.detectorScheduling = it
                    }
                }
                when (decision.action) {
                    StuckCheckAction.CAPTURE_ANR -> captureAnr(requireNotNull(request))
                    StuckCheckAction.FINISH_BLOCK -> finishBlock()
                    StuckCheckAction.ENTER_SUSPECT, StuckCheckAction.SAMPLE_SUSPECT ->
                        nextCheckUptime = nextStackCheckUptime()
                    StuckCheckAction.WAIT, StuckCheckAction.ALIGN_TARGET -> Unit
                }
            },
            scheduleNext = { scheduleTimeoutAt(nextCheckUptime) },
            onFailure = {
                AnrLog.v("detector check failed: ${it.javaClass.simpleName}")
                // 确认采集失败也立即进入下一轮，普通失败按原间隔重试，且统一只重排一次。
                val delay = if (request != null) 0L else {
                    minOf(config.stuckThresholdMs, config.suspectStackIntervalMs).coerceAtLeast(1L)
                }
                nextCheckUptime = SystemClock.uptimeMillis() + delay
            },
            afterCheck = {
                // 本线程自行收口，无需通知 Signal；按身份清除，避免旧轮次影响新请求。
                if (request != null) pendingAnr.clear(request)
            },
        )
    }

    private fun nextStackCheckUptime(): Long {
        val interval = ProgressiveStackSampling.nextIntervalMs(
            completedSupplementalSamples = suspectState?.supplementalSampleCount ?: 0,
            config = config,
        )
        // 采样后按实际保留次数安排下一次检查；从完成时刻起算，避免慢dump后连续追赶抓栈。
        return SystemClock.uptimeMillis() + interval
    }

    private fun scheduleTimeoutAt(targetUptime: Long) {
        if (!running || targetUptime <= 0L) return
        timeoutDueUptime = targetUptime
        handler?.postAtTime(timeoutCommand, targetUptime)
    }

    /**
     * 最终确认 ANR 后提交。历史收口在 anr-detector 串行执行，文件分析和写入交给存储线程。
     * 提交后立即返回；检测线程在结束后自行清除请求，不回调 Signal。
     */
    fun onSignalConfirmed(messageId: Long, event: AnrEvent) {
        if (!running) return
        val request = PendingAnr(messageId, event)
        if (!pendingAnr.trySet(request)) return
        // 只投递一次跨线程交接；在检测 Looper 内直接复用现有入口，不再建立独立采集任务。
        val accepted = handler?.post {
            // 普通检查可能已抢先处理该请求，迟到的唤醒不能再次消费同一请求。
            if (pendingAnr.current !== request) return@post
            handler?.removeCallbacks(timeoutCommand)
            handleTimeout(scheduled = false)
        } == true
        if (!accepted) pendingAnr.clear(request)
    }

    private fun captureAnr(request: PendingAnr) {
        runCatching { finishConfirmedBlock(request.messageId, request.event.confirmSource) }.onFailure {
            AnrLog.v("finish confirmed BLOCK failed: ${it.javaClass.simpleName}")
        }
    }

    private fun finishConfirmedBlock(messageId: Long, source: ConfirmSource) {
        // 只收口信号关联的历史；独立 ANR 系统报告已由 Signal 链路保存，不依赖此处是否匹配。
        emitBlock(messageId, onConfirmedBlock, "ANR confirmed", confirmSource = source)
    }

    private fun enterSuspect(messageId: Long, dueAt: Long, enteredAt: Long) {
        if (completionGate.isCompleted(messageId)) return
        val samples = BlockStackBuffer()
        val initialSnapshot = capturer.capture(SnapshotReason.BLOCK_SUSPECT, samples, dueAt, enteredAt)
        suspectState = SuspectState(
            eventId = reportIds.eventIdForMessage(messageId),
            messageId = messageId,
            snapshot = initialSnapshot,
            samples = samples,
        )
        AnrLog.v("enter SUSPECT, messageId=$messageId")
    }

    private fun sampleSuspectStack(currentMessageId: Long, dueAt: Long, enteredAt: Long) {
        val state = suspectState ?: return
        if (state.messageId != currentMessageId) return
        if (state.supplementalSampleCount >= config.maxSuspectStackSamples) return
        state.addSupplementalSample(capturer.captureMainStackOnly(), dueAt, enteredAt)
    }

    private fun finishBlock() {
        val state = suspectState ?: return
        // 此时原消息已经 onDispatchEnd；刷新后才能把恢复消息自身写入 BLOCK 时间线。
        val recoveredMessages = timeline.snapshotMessages()
        emitBlock(state.messageId, onEvent, "message recovered", recoveredMessages)
    }

    private fun emitBlock(
        messageId: Long,
        eventConsumer: (AnrEvent) -> Unit,
        cause: String,
        recoveredMessages: List<MessageEvent>? = null,
        confirmSource: ConfirmSource = ConfirmSource.NONE,
    ) {
        val state = suspectState ?: return
        if (!completionGate.tryComplete(messageId, state.messageId)) return
        // 确认和恢复共用一次性收口；先释放活动状态，后台仍排队时也不能重新采样/提交同一消息。
        suspectState = null
        val snapshot = state.finish(recoveredMessages)
        val event = buildEvent(state, snapshot, confirmSource)
        AnrLog.v("finish BLOCK cause=$cause messageId=${state.messageId}")
        eventConsumer(event)
    }

    /** BLOCK 保留历史类型；确认收口时同时保存实际确认来源，普通恢复仍为 NONE。 */
    private fun buildEvent(
        state: SuspectState,
        snapshot: AnrSnapshot,
        confirmSource: ConfirmSource,
    ): AnrEvent = AnrEvent(
        eventId = state.eventId,
        messageId = state.messageId,
        processName = ProcessNameProvider.current(context),
        state = AnrState.BLOCK,
        confirmSource = confirmSource,
        scene = sceneProvider(),
        foreground = foregroundProvider(),
        snapshots = listOf(snapshot),
        meta = metaProvider(),
        detectorScheduling = state.detectorScheduling,
    )

    // endregion

    fun stop() {
        running = false
        queueProbe?.stop()
        queueProbe = null
        pendingAnr.clear()
        val target = handler
        val worker = thread
        // 清除请求后，已入队的旧唤醒会按身份检查自行跳过。
        target?.removeCallbacks(timeoutCommand)
        worker?.quitSafely()
        if (worker != null && worker !== Thread.currentThread()) {
            runCatching { worker.join(1_000L) }
        }
        handler = null
        thread = null
    }
}

internal enum class StuckCheckAction {
    CAPTURE_ANR,
    WAIT,
    ALIGN_TARGET,
    ENTER_SUSPECT,
    SAMPLE_SUSPECT,
    FINISH_BLOCK,
}

internal data class StuckCheckDecision(
    val action: StuckCheckAction,
    /** 运行期间始终安排下一次检查；恢复或确认收口后立即重新读取当前消息。 */
    val nextCheckUptime: Long,
)

/**
 * 纯判定策略：ANR 请求优先收口历史；否则以消息结束或切换作为恢复边界。
 * 目标时间未到就重新对齐；到达后，无 SUSPECT 则首次抓栈，已有 SUSPECT 则继续补抓。
 */
internal object StuckCheckPolicy {
    fun decide(
        nowUptime: Long,
        currentMessageId: Long,
        currentTargetUptime: Long,
        suspectMessageId: Long,
        suspectStackIntervalMs: Long,
        stuckThresholdMs: Long,
        hasPendingAnr: Boolean = false,
        currentMessageCompleted: Boolean = false,
    ): StuckCheckDecision {
        // ANR 是已确认的外部请求，优先于消息恢复、空闲和阈值判断，不能因现场已变化而漏采。
        if (hasPendingAnr) {
            return StuckCheckDecision(StuckCheckAction.CAPTURE_ANR, nowUptime)
        }
        val idleInterval = stuckThresholdMs.coerceAtLeast(1L)
        // 原消息恢复后先收口: 换消息的时候，可能currentTargetUptime=0，因为有竞争关系。
        if (suspectMessageId != 0L &&
            (currentMessageId != suspectMessageId || currentTargetUptime == 0L)
        ) {
            return StuckCheckDecision(StuckCheckAction.FINISH_BLOCK, nowUptime)
        }
        // 空闲必须保持检查；不然检测线程会停止的。
        if (currentMessageId == 0L || currentTargetUptime == 0L) {
            return StuckCheckDecision(
                action = StuckCheckAction.WAIT,
                nextCheckUptime = nowUptime + idleInterval,
            )
        }
        // 已输出 BLOCK 的原消息可能仍在执行；继续检查恢复，但不能重新建立一轮 SUSPECT。
        if (currentMessageCompleted) {
            return StuckCheckDecision(StuckCheckAction.WAIT, nowUptime + idleInterval)
        }
        // 这个时间小于它，说明消息已经更新了，对齐新的额抓栈时间。
        if (nowUptime < currentTargetUptime) {
            return StuckCheckDecision(
                action = StuckCheckAction.ALIGN_TARGET,
                nextCheckUptime = currentTargetUptime,
            )
        }
        return StuckCheckDecision(
            action = if (suspectMessageId == 0L) {
                StuckCheckAction.ENTER_SUSPECT
            } else {
                StuckCheckAction.SAMPLE_SUSPECT
            },
            nextCheckUptime = nowUptime + suspectStackIntervalMs.coerceAtLeast(1L),
        )
    }
}

/** 所有检查共用的内联生命周期，不创建 Runnable；异常和停止也必须完成请求通知。 */
internal inline fun runStuckCheck(
    isRunning: () -> Boolean,
    executeAction: () -> Unit,
    scheduleNext: () -> Unit,
    onFailure: (Throwable) -> Unit,
    afterCheck: () -> Unit,
) {
    try {
        if (isRunning()) executeAction()
    } catch (error: Throwable) {
        onFailure(error)
    } finally {
        try {
            if (isRunning()) scheduleNext()
        } catch (error: Throwable) {
            onFailure(error)
        } finally {
            afterCheck()
        }
    }
}

/**
 * 将已去重的首次及补抓采样交接为不可变报告；不分析调用树，不复制帧字符串。
 * 仅用匹配的结束记录校正补采估值，不回扫采样列表。
 */
internal object BlockSnapshotMerger {
    fun merge(
        snapshot: AnrSnapshot,
        samples: BlockStackBuffer,
        recoveredMessages: List<MessageEvent>? = null,
        estimatedElapsed: Long = snapshot.currentMessage?.elapsed ?: 0L,
    ): AnrSnapshot {
        val captured = samples.snapshot(snapshot)
        val current = finalCurrentMessage(snapshot.currentMessage, recoveredMessages, estimatedElapsed)
        if (recoveredMessages == null && current === captured.currentMessage) return captured
        return captured.copy(
            messages = recoveredMessages ?: captured.messages,
            currentMessage = current,
        )
    }

    private fun finalCurrentMessage(
        current: CurrentMessage?,
        recoveredMessages: List<MessageEvent>?,
        estimatedElapsed: Long,
    ): CurrentMessage? {
        if (current == null || current.messageId <= 0L || current.startUptime < 0L) return current
        val completed = recoveredMessages?.lastOrNull {
            it.messageId == current.messageId && it.startUptime == current.startUptime &&
                it.wallDuration >= 0L &&
                (it.type == MessageEventType.SLOW || it.type == MessageEventType.COMPONENT)
        }
        val elapsed = completed?.wallDuration ?: estimatedElapsed
        return if (elapsed == current.elapsed) current else current.copy(elapsed = elapsed)
    }
}

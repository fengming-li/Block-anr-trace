package com.anr.trace.anr

import android.content.Context
import android.os.SystemClock
import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.anr.trace.EventMeta
import com.anr.trace.QueueBlockEvidence
import com.anr.trace.SigQuitEvent
import com.anr.trace.SignalAnrBridge
import com.anr.trace.SignalEvidence
import com.anr.trace.SystemAnrInfo
import com.anr.trace.block.StuckDetector
import com.anr.trace.report.AnrReportIds
import com.anr.trace.timeline.QueueDumper
import com.anr.trace.utils.AnrLog
import com.anr.trace.utils.InFlightSlot
import com.anr.trace.utils.ProcessNameProvider
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 真实 ANR 信号判定器。
 *
 * 判定逻辑与普通 [StuckDetector] 解耦：只有 Native 收到外部 SIGQUIT 才建立候选，然后按 Matrix 规则
 * `SIGQUIT && (queueBlocked || isNotResponding)` 确认。候选阶段只采集轻量判定证据，不抓栈且
 * 不干预 StuckDetector；确认后在本线程保存系统摘要，并通知 anr-detector 收口已有 BLOCK。
 */
internal class SignalAnrDetector(
    private val context: Context,
    private val config: AnrMonitorConfig,
    private val foregroundProvider: () -> Boolean,
    private val sceneProvider: () -> String?,
    private val metaProvider: () -> EventMeta,
    private val reportIds: AnrReportIds,
    private val messageIdProvider: (Long) -> Long,
    private val onSignalConfirmed: (Long, AnrEvent) -> Unit,
    private val onAnrReport: (AnrEvent, Boolean) -> Unit,
) {

    private data class SignalCandidate(
        val messageId: Long,
        val processName: String,
        val scene: String?,
        val foreground: Boolean,
        val signalEvidence: SignalEvidence,
        val queueEvidence: QueueBlockEvidence,
        val meta: EventMeta,
    )

    private val running = AtomicBoolean(false)
    private val candidateGate = InFlightSlot<Any>()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "anr-signal-detector").apply { isDaemon = true }
    }

    @Volatile
    private var installStatus: SignalAnrBridge.InstallStatus? = null

    val installed: Boolean
        get() = installStatus == SignalAnrBridge.InstallStatus.INSTALLED ||
            installStatus == SignalAnrBridge.InstallStatus.ALREADY_INSTALLED

    val channelName: String
        get() = if (installed) "SIGQUIT" else "SIGQUIT_UNAVAILABLE"

    fun start() {
        if (!config.signalAnrEnabled || !running.compareAndSet(false, true)) return
        installStatus = SignalAnrBridge.install(::onSigQuit)
        if (!installed) {
            running.set(false)
            AnrLog.v("signal bridge unavailable: $installStatus")
        }
    }

    private fun onSigQuit(event: SigQuitEvent) {
        if (!running.get()) return
        val token = Any()
        if (!candidateGate.trySet(token)) return
        runCatching {
            executor.execute { evaluate(event, token) }
        }.onFailure {
            candidateGate.clear(token)
            AnrLog.v("schedule signal candidate failed: ${it.javaClass.simpleName}")
        }
    }

    private fun evaluate(nativeEvent: SigQuitEvent, token: Any) {
        try {
            if (!running.get()) return
            // 在等待系统摘要前按信号时刻固定关联，后续恢复或切换消息不会改变它。
            val messageId = runCatching { messageIdProvider(nativeEvent.receivedUptimeMillis) }.getOrDefault(0L)
            // 候选任务结束后同一消息可能仍未恢复，跳过重复信号以免再次查询和覆盖首份现场。
            if (reportIds.isConfirmed(messageId)) return
            val foreground = foregroundProvider()
            val signalEvidence = nativeEvent.toEvidence()
            val queueEvidence = QueueDumper.inspectHeadBlock(
                foreground = foreground,
                foregroundThresholdMs = config.foregroundQueueBlockedThresholdMs,
                backgroundThresholdMs = config.backgroundQueueBlockedThresholdMs,
            )
            val candidate = SignalCandidate(
                messageId = messageId,
                processName = ProcessNameProvider.current(context),
                scene = sceneProvider(),
                foreground = foreground,
                signalEvidence = signalEvidence,
                queueEvidence = queueEvidence,
                meta = metaProvider(),
            )

            val initialInfo = SystemAnrInfoReader.read(context)
            val immediateSource = SignalAnrDecision.confirmSource(
                queueBlocked = queueEvidence.blocked,
                notResponding = initialInfo.available,
            )
            if (immediateSource != null) {
                finishConfirmed(candidate, immediateSource, initialInfo)
                return
            }

            val deadline = nativeEvent.receivedUptimeMillis + config.signalConfirmTimeoutMs
            while (running.get() && SystemClock.uptimeMillis() < deadline) {
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0L) break
                Thread.sleep(minOf(config.confirmIntervalMs.coerceAtLeast(1L), remaining))
                val info = SystemAnrInfoReader.read(context)
                if (info.available) {
                    finishConfirmed(candidate, ConfirmSource.SIGQUIT_NOT_RESPONDING, info)
                    return
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Throwable) {
            // 监控自身失败不能影响宿主；未确认候选不会落盘或上报。
            AnrLog.v("signal candidate failed: ${error.javaClass.simpleName}")
        } finally {
            // 候选覆盖系统摘要查询与落盘，避免迟到报告期间重复 SIGQUIT 堆积任务。
            candidateGate.clear(token)
        }
    }

    private fun finishConfirmed(
        candidate: SignalCandidate,
        source: ConfirmSource,
        initialInfo: SystemAnrInfo,
    ) {
        val eventId = reportIds.tryConfirm(candidate.messageId) ?: return
        val event = AnrEvent(
            eventId = eventId,
            messageId = candidate.messageId.takeIf { it > 0L },
            processName = candidate.processName,
            state = AnrState.ANR,
            confirmSource = source,
            scene = candidate.scene,
            foreground = candidate.foreground,
            signalEvidence = candidate.signalEvidence,
            queueBlockEvidence = candidate.queueEvidence,
            meta = candidate.meta,
        )
        reportConfirmedAnr(
            event = event,
            initialInfo = initialInfo,
            deadlineUptime = candidate.signalEvidence.receivedUptimeMillis + config.signalConfirmTimeoutMs,
            intervalMs = config.confirmIntervalMs,
            running = running::get,
            now = SystemClock::uptimeMillis,
            sleep = Thread::sleep,
            readInfo = { SystemAnrInfoReader.read(context) },
            publish = onAnrReport,
            closeBlock = {
                // BLOCK 收口失败不应中断独立 ANR 报告；这里仍只提交，不等待 detector 或主线程。
                runCatching { onSignalConfirmed(candidate.messageId, event) }.onFailure {
                    AnrLog.v("confirmed BLOCK handoff failed: ${it.javaClass.simpleName}")
                }
            },
        )
    }

    fun stop() {
        running.set(false)
        if (installed) {
            runCatching { SignalAnrBridge.uninstall() }
        }
        installStatus = null
        executor.shutdownNow()
        candidateGate.clear()
    }

    private fun SigQuitEvent.toEvidence(): SignalEvidence = SignalEvidence(
        senderPid = senderPid,
        senderUid = senderUid,
        signalCode = signalCode,
        receivedUptimeMillis = receivedUptimeMillis,
        forwardedToSignalCatcher = forwardedToSignalCatcher,
    )
}

/** 组合规则保持为纯函数，避免状态机重构时退化为单证据确认。 */
internal object SignalAnrDecision {
    fun confirmSource(queueBlocked: Boolean, notResponding: Boolean): ConfirmSource? = when {
        queueBlocked && notResponding -> ConfirmSource.SIGQUIT_QUEUE_BLOCKED_AND_NOT_RESPONDING
        queueBlocked -> ConfirmSource.SIGQUIT_QUEUE_BLOCKED
        notResponding -> ConfirmSource.SIGQUIT_NOT_RESPONDING
        else -> null
    }
}

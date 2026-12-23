package com.anr.trace

import androidx.annotation.Keep
import com.anr.trace.anr.HistoricalAnrReport
import com.anr.trace.anr.HistoricalExitDetails
import com.anr.trace.anr.HistoricalTrace
import com.anr.trace.utils.toJson
import java.io.File

/** 每个事件只写一次关联信息。未知消息、页面及历史进程的前后台状态均省略。 */
@Keep
data class ReportEvent(
    val eventId: String,
    val confirmSource: ConfirmSource,
    val messageId: Long? = null,
    val foreground: Boolean? = null,
    val scene: String? = null,
    val associationStatus: String? = null,
    val detectorScheduling: DetectorScheduling? = null,
)

internal fun AnrEvent.reportEvent() = ReportEvent(
    eventId = eventId,
    confirmSource = confirmSource,
    // 时间线可能带有多条历史消息，只有检测时绑定的 ID 能代表本次事件。
    messageId = messageId?.takeIf { it > 0L },
    foreground = foreground,
    scene = scene,
    detectorScheduling = detectorScheduling,
)

/** 单事件落盘模型独立于 listener，避免在事件列表中再次序列化大栈和 ART 原文。 */
@Keep
internal class SingleEventReport(
    val reportKind: String,
    val processName: String,
    val type: String,
    val createdWallTime: Long,
    val meta: EventMeta,
    val events: List<ReportEvent>,
    val snapshots: List<AnrSnapshot>? = null,
    val signalEvidence: SignalEvidence? = null,
    val queueBlockEvidence: QueueBlockEvidence? = null,
    val systemAnrInfo: SystemAnrInfo? = null,
    val exitId: String? = null,
    val collectedUptime: Long? = null,
    val exitInfo: HistoricalExitDetails? = null,
    val trace: HistoricalTrace? = null,
    val queueDelay: QueueDelayEvidence? = null,
) {
    fun fileIn(directory: File, id: String = events.single().eventId): File =
        if (reportKind == "BLOCK" && queueDelay != null) File(directory, "Block-Delay-$id.json")
        else reportFile(directory, reportKind, id)
}

internal fun AnrEvent.asReport() = SingleEventReport(
    reportKind = state.name,
    processName = processName,
    type = type,
    createdWallTime = createdWallTime,
    meta = meta,
    events = listOf(reportEvent()),
    snapshots = snapshots.takeIf { state == AnrState.BLOCK || it.isNotEmpty() },
    signalEvidence = signalEvidence,
    queueBlockEvidence = queueBlockEvidence,
    systemAnrInfo = systemAnrInfo,
    queueDelay = queueDelay,
)

internal fun HistoricalAnrReport.asReport() = SingleEventReport(
    reportKind = "ANR_EXIT",
    processName = processName,
    type = type,
    createdWallTime = collectedWallTime,
    meta = meta,
    // 回捞成功后文件名跟随实时事件，稳定的 exitId 仍用于退出记录去重。
    events = listOf(ReportEvent(eventId, ConfirmSource.EXIT_INFO, associationStatus = associationStatus)),
    exitId = exitId,
    collectedUptime = collectedUptime,
    exitInfo = exitInfo,
    trace = trace,
)

private fun reportFile(directory: File, kind: String, id: String): File {
    // 进程名已在 JSON 中，文件名只保留内容前缀和事件 ID 或批次 ID。
    val prefix = when (kind) {
        "ANR" -> "ANR-CPUInfo"
        "ANR_EXIT" -> "ANR-EXIT-SystemInfo"
        else -> kind
    }
    return File(directory, "$prefix-$id.json")
}

internal fun BlockBatch.writeTo(directory: File): File =
    reportFile(directory, reportKind, batchId).also { it.writeText(toJson()) }

internal fun SingleEventReport.writeTo(directory: File): File =
    fileIn(directory).also { it.writeText(toJson()) }

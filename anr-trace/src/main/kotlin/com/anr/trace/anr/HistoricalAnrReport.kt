package com.anr.trace.anr

import androidx.annotation.Keep
import com.anr.trace.EventMeta
import java.util.UUID

/** 系统历史现场与当前采集环境分开记录，避免把重启后的状态归给上次 ANR。 */
@Keep
internal data class HistoricalAnrReport(
    val eventId: String,
    val processName: String,
    val collectedWallTime: Long,
    val collectedUptime: Long,
    val exitInfo: HistoricalExitDetails,
    val trace: HistoricalTrace,
    // 记录本次回捞环境，不能假定历史进程与当前进程使用相同版本。
    val meta: EventMeta = EventMeta(channel = "EXIT_INFO"),
    val associationStatus: String = "UNLINKED",
    // 仅在关联到带构建类型的实时 ANR 后回填，避免把当前安装版本归给历史进程。
    val type: String = "unknown",
    /** 系统退出记录的稳定去重键，关联后 eventId 与实时报告共用，exitId 不变。 */
    val exitId: String = eventId,
)

@Keep
internal data class HistoricalExitDetails(
    val pid: Int,
    val timestamp: Long,
    val importance: Int,
    /** 保留系统最近一次采样的 kB 原值，避免转换单位时丢失精度。 */
    val pssKb: Long,
    /** ANR 恢复后因其他原因退出时，保留系统记录的实际退出原因。 */
    val subsequentExitReason: Int? = null,
)

@Keep
internal data class HistoricalTrace(
    val status: String,
    val text: String? = null,
    val capturedBytes: Int = 0,
    val maxBytes: Int,
    val error: String? = null,
    val source: String = "ApplicationExitInfo.getTraceInputStream",
) {
    val isFinal: Boolean get() = status == "COMPLETE" || status == "TRUNCATED"
}

internal object HistoricalAnrIdentity {
    fun of(processName: String, pid: Int, timestamp: Long, reason: Int): String =
        UUID.nameUUIDFromBytes("$processName\u0000$pid\u0000$timestamp\u0000$reason".toByteArray(Charsets.UTF_8))
            .toString()
}

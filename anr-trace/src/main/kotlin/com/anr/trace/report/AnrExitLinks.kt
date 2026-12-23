package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.anr.HistoricalAnrReport
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale
import java.util.UUID

/** 按进程隔离的轻量索引；只在信号报告保存和历史回捞时使用，不依赖上传后可能已删除的文件。 */
internal object AnrExitLinks {
    private const val LIMIT = 64
    private const val TOLERANCE_MS = 2_000L
    private val header = Regex(
        """(?m)^----- pid (\d+) at (\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(?:\.\d{1,9})?[+-]\d{2}:?\d{2}) -----\r?\nCmd line: ([^\r\n]+)""",
    )
    private val timestamp = DateTimeFormatterBuilder()
        .appendPattern("uuuu-MM-dd HH:mm:ss")
        .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
        .appendOffset("+HHMM", "Z")
        .toFormatter(Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

    /** 只接受宿主已知的构建类型，旧索引缺少类型时保留 unknown。 */
    private fun buildType(value: String?): String = when (value) {
        "debug", "release" -> value
        else -> "unknown"
    }

    /** 进程名由偏好键隔离，首写和系统摘要更新复用同一项。 */
    fun remember(records: Set<String>, event: AnrEvent): Set<String> {
        val info = event.systemAnrInfo ?: return records
        val signal = event.signalEvidence ?: return records
        val delay = info.captureUptime - signal.receivedUptimeMillis
        if (delay < 0 || info.pid <= 0 || signal.receivedUptimeMillis <= 0) return records
        val wall = info.captureWallTime - delay
        val suffix = "|${event.eventId}"
        if (wall <= 0 || records.any { it.endsWith(suffix) }) return records
        // 回捞时应用可能已更新或原报告已上传，随信号保存原类型，末尾保留事件 ID 供去重。
        return (records + "$wall|${info.pid}|${buildType(event.type)}|${event.eventId}")
            .sortedByDescending { it.substringBefore('|').toLongOrNull() ?: 0L }
            .take(LIMIT).toSet()
    }

    /** 索引的第二列是 PID，仅用来缩小需要打开 trace 的候选范围。 */
    fun signalPids(records: Set<String>): Set<Int> = records.mapNotNullTo(mutableSetOf()) {
        it.substringAfter('|').substringBefore('|').toIntOrNull()
    }

    fun resolveForCollection(report: HistoricalAnrReport, records: Set<String>): HistoricalAnrReport? {
        val linked = associate(report, records)
        // 非 ANR 退出必须有唯一的原始 ANR 信号与 ART 头匹配，防止 PID 复用产生误报。
        if (report.exitInfo.subsequentExitReason != null && linked.associationStatus != "MATCHED_ART_TIME") {
            return null
        }
        return linked
    }

    fun associate(report: HistoricalAnrReport, records: Set<String>): HistoricalAnrReport {
        // 退出时间可能晚于 ART dump 数十秒，不能拿它去选“最近”的 SIGQUIT。
        if (records.isEmpty() || !report.trace.isFinal) return report
        val text = report.trace.text ?: return report
        val match = header.find(text.take(64 * 1024)) ?: return report
        val (pid, date, process) = match.destructured
        if (pid.toIntOrNull() != report.exitInfo.pid || process.trim() != report.processName) return report
        val time = runCatching {
            val normalized = if (date[date.length - 3] == ':') date.removeRange(date.length - 3, date.length - 2) else date
            OffsetDateTime.parse(normalized, timestamp).toInstant().toEpochMilli()
        }.getOrNull() ?: return report
        if (time <= 0L || time > report.exitInfo.timestamp + TOLERANCE_MS) return report
        // 同一进程可能收到多次信号；只能接受唯一候选，不允许把索引内容直接用作文件路径。
        val candidates = records.mapNotNull { record ->
            val parts = record.split('|')
            // 同时读取旧的 wall|pid|eventId 和新的 wall|pid|type|eventId。
            if (parts.size !in 3..4 || parts[1] != pid) return@mapNotNull null
            val signalTime = parts[0].toLongOrNull() ?: return@mapNotNull null
            if (signalTime !in (time - TOLERANCE_MS)..(time + TOLERANCE_MS)) return@mapNotNull null
            val id = parts.last()
            if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return@mapNotNull null
            id to if (parts.size == 4) buildType(parts[2]) else "unknown"
        }
        val id = candidates.map { it.first }.distinct().singleOrNull() ?: return report
        // 仅在同一事件的已知类型一致时回填，不能用本次启动的构建类型兜底。
        val type = candidates.map { it.second }.filterNot { it == "unknown" }.distinct().singleOrNull() ?: "unknown"
        return report.copy(eventId = id, associationStatus = "MATCHED_ART_TIME", type = type)
    }
}

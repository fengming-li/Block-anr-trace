package com.anr.trace.anr

import com.anr.trace.AnrEvent
import com.anr.trace.SystemAnrInfo

/** 只在已确认之后调用；先留下文件，再等待迟到的系统摘要，避免进程被杀前没有任何 ANR 记录。 */
internal fun reportConfirmedAnr(
    event: AnrEvent,
    initialInfo: SystemAnrInfo,
    deadlineUptime: Long,
    intervalMs: Long,
    running: () -> Boolean,
    now: () -> Long,
    sleep: (Long) -> Unit,
    readInfo: () -> SystemAnrInfo,
    publish: (AnrEvent, Boolean) -> Unit,
    closeBlock: () -> Unit,
) {
    if (!running()) return
    publish(event.copy(systemAnrInfo = initialInfo), initialInfo.available)
    closeBlock()
    if (initialInfo.available) return
    var latest = initialInfo
    while (running()) {
        val remaining = deadlineUptime - now()
        if (remaining <= 0) break
        sleep(minOf(intervalMs.coerceAtLeast(1L), remaining))
        if (!running()) return
        latest = readInfo()
        if (latest.available) break
    }
    if (!running()) return
    // 超时仍保存确认依据和最后一次查询结果；未知信息不冒充完整系统报告。
    val finalInfo = if (latest.available) latest else latest.copy(status = "TIMED_OUT")
    publish(event.copy(systemAnrInfo = finalInfo), true)
}

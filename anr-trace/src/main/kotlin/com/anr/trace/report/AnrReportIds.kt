package com.anr.trace.report

import java.util.UUID

/** 两个检测线程共享同一会话种子；无需等待对方，也不在每条主线程消息上创建 UUID。 */
internal class AnrReportIds {
    private val session = UUID.randomUUID()
    // 只在单线程 signal executor 确认时推进，普通 BLOCK 计算不读写这个水位。
    private var lastConfirmedMessageId = 0L

    fun eventIdForMessage(messageId: Long): String {
        require(messageId > 0L)
        return UUID.nameUUIDFromBytes("$session:$messageId".toByteArray(Charsets.UTF_8)).toString()
    }

    // 信号串行处理，主线程消息序号单调递增。未知消息不能与其他信号合并。
    fun isConfirmed(messageId: Long): Boolean = messageId in 1..lastConfirmedMessageId

    fun tryConfirm(messageId: Long): String? {
        if (messageId <= 0L) return UUID.randomUUID().toString()
        if (isConfirmed(messageId)) return null
        // 只有确认成立才推进，避免未确认候选或先恢复的 BLOCK 抢占 ANR 的首次记录。
        val eventId = eventIdForMessage(messageId)
        lastConfirmedMessageId = messageId
        return eventId
    }
}

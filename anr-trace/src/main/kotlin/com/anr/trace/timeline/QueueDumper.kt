package com.anr.trace.timeline

import android.os.Looper
import android.os.Message
import android.os.MessageQueue
import android.os.SystemClock
import com.anr.trace.QueueBlockEvidence
import com.anr.trace.QueueBlockReason
import com.anr.trace.QueueItem

/**
 * 读取主线程消息队列中尚未执行的消息，即时间线的「将来」部分。
 *
 * 用途：判断主线程是「执行慢」还是「被堵住」。若队列中大量消息已到期很久仍未处理，
 * 或存在同步屏障（barrier），说明问题不在当前消息本身。
 */
internal object QueueDumper {

    /**
     * 反射遍历队列链表。
     *
     * 为什么不加锁：严格做法是 `synchronized (queue)` 后再遍历，但 ANR 现场持有主线程队列锁
     * 会阻塞主线程恢复，把监控本身变成故障放大器。这里选择无锁读取，代价是可能读到瞬时不一致的
     * 链表；用最大条数上限兜住异常情况（包括链表被并发修改导致的环），保证不会死循环。
     */
    fun dump(maxItems: Int): List<QueueItem> {
        val queue = mainQueue() ?: return emptyList()
        val head = readHeadMessage(queue) ?: return emptyList()
        val now = SystemClock.uptimeMillis()
        val result = ArrayList<QueueItem>(minOf(maxItems, 16))
        var current: Message? = head
        var count = 0
        while (current != null && count < maxItems) {
            result.add(toItem(current, now))
            current = readNextMessage(current)
            count++
        }
        return result
    }

    /** 队首消息的文本描述，仅在需要落盘时调用（toString 有成本）。 */
    fun headMessageDescription(): String? = runCatching {
        val queue = mainQueue() ?: return null
        readHeadMessage(queue)?.toString()
    }.getOrNull()

    /**
     * 检查主线程队首是否已经到期过久。
     *
     * 该读取故意不持有 MessageQueue 锁：信号到达时主线程可能正持锁卡住，后台检测线程若等待同一把锁
     * 会错过确认窗口。反射失败、队列为空和 when 无效均作为可观测降级结果返回，而不是误判 blocked。
     */
    fun inspectHeadBlock(
        foreground: Boolean,
        foregroundThresholdMs: Long,
        backgroundThresholdMs: Long,
    ): QueueBlockEvidence {
        val threshold = if (foreground) foregroundThresholdMs else backgroundThresholdMs
        val queue = mainQueue() ?: return unavailableEvidence(
            foreground = foreground,
            threshold = threshold,
            reason = QueueBlockReason.QUEUE_UNAVAILABLE,
        )
        val field = headField ?: return unavailableEvidence(
            foreground = foreground,
            threshold = threshold,
            reason = QueueBlockReason.REFLECTION_UNAVAILABLE,
        )
        val headResult = runCatching { field.get(queue) as? Message }
        if (headResult.isFailure) {
            return unavailableEvidence(
                foreground = foreground,
                threshold = threshold,
                reason = QueueBlockReason.REFLECTION_UNAVAILABLE,
            )
        }
        val head = headResult.getOrNull() ?: return unavailableEvidence(
            foreground = foreground,
            threshold = threshold,
            reason = QueueBlockReason.EMPTY,
        )
        return evaluateHeadBlock(
            headWhen = head.`when`,
            now = SystemClock.uptimeMillis(),
            foreground = foreground,
            foregroundThresholdMs = foregroundThresholdMs,
            backgroundThresholdMs = backgroundThresholdMs,
        ).copy(headMessage = runCatching { head.toString() }.getOrNull())
    }

    /** 纯计算部分单独保留，确保边界值可由 host test 覆盖。 */
    internal fun evaluateHeadBlock(
        headWhen: Long,
        now: Long,
        foreground: Boolean,
        foregroundThresholdMs: Long,
        backgroundThresholdMs: Long,
    ): QueueBlockEvidence {
        val threshold = if (foreground) foregroundThresholdMs else backgroundThresholdMs
        if (headWhen <= 0L) {
            return unavailableEvidence(
                foreground = foreground,
                threshold = threshold,
                reason = QueueBlockReason.INVALID_WHEN,
            )
        }
        val delay = headWhen - now
        val blocked = delay < -threshold
        return QueueBlockEvidence(
            blocked = blocked,
            headDelayMillis = delay,
            thresholdMillis = threshold,
            foreground = foreground,
            reason = if (blocked) QueueBlockReason.BLOCKED else QueueBlockReason.NOT_BLOCKED,
        )
    }

    private fun unavailableEvidence(
        foreground: Boolean,
        threshold: Long,
        reason: QueueBlockReason,
    ): QueueBlockEvidence = QueueBlockEvidence(
        blocked = false,
        thresholdMillis = threshold,
        foreground = foreground,
        reason = reason,
    )

    private fun mainQueue(): MessageQueue? = runCatching { Looper.getMainLooper().queue }.getOrNull()

    private val headField by lazy {
        runCatching {
            MessageQueue::class.java.getDeclaredField("mMessages").apply { isAccessible = true }
        }.getOrNull()
    }

    private val nextField by lazy {
        runCatching {
            Message::class.java.getDeclaredField("next").apply { isAccessible = true }
        }.getOrNull()
    }

    private fun readHeadMessage(queue: MessageQueue): Message? = runCatching {
        headField?.get(queue) as? Message
    }.getOrNull()

    private fun readNextMessage(message: Message): Message? = runCatching {
        nextField?.get(message) as? Message
    }.getOrNull()

    private fun toItem(message: Message, now: Long): QueueItem {
        // target 为 null 即同步屏障消息，它会挡住后续同步消息造成主线程假死
        val isBarrier = message.target == null
        val msgWhen = message.`when`
        return QueueItem(
            whenRelative = if (msgWhen > 0L) msgWhen - now else 0L,
            targetClass = message.target?.javaClass?.name,
            what = message.what,
            callbackClass = message.callback?.javaClass?.name,
            isBarrier = isBarrier,
        )
    }
}

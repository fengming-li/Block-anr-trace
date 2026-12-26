package com.anr.trace.report

import com.anr.trace.AnrSnapshot
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType
import com.anr.trace.stack.resolveThreads

/**
 * 把快照渲染成按时间排序的可读文本。
 *
 * 消息按 startUptime 排序，便于验证与本地排查时回放主线程执行情况。
 *
 * 仅用于调试输出，不参与上报，生产路径不调用。
 */
internal object SnapshotFormatter {

    private const val KIND_WIDTH = 9

    fun format(snapshot: AnrSnapshot): String = buildString {
        appendLine("=== ANR SNAPSHOT [${snapshot.reason}] uptime=${snapshot.captureUptime} " +
            "cost=${snapshot.captureCostMs}ms ===")
        appendCurrentMessage(snapshot)
        appendTimeline(snapshot)
        appendPendingQueue(snapshot)
        appendThreads(snapshot)
    }

    private fun StringBuilder.appendCurrentMessage(snapshot: AnrSnapshot) {
        val current = snapshot.currentMessage
        if (current == null) {
            appendLine("current: <none, main thread idle>")
            return
        }
        append("current: elapsed=${current.elapsed}ms msgId=${current.messageId}")
        current.msg?.let { append(" msg=$it") }
        appendLine()
    }

    private fun StringBuilder.appendTimeline(snapshot: AnrSnapshot) {
        appendLine("--- message timeline ---")
        if (snapshot.messages.isEmpty()) {
            appendLine("  <empty>")
            return
        }
        // 只回放消息时间线，避免保留已从快照契约移除的调度偏差归并逻辑。
        snapshot.messages.sortedBy { it.startUptime }.forEach {
            appendLine("  ${it.startUptime}  ${describeMessage(it)}")
        }
    }

    private fun describeMessage(event: MessageEvent): String = when (event.type) {
        MessageEventType.WINDOW -> pad("WINDOW") +
            "count=${event.count} cpu=${event.cpuDuration}ms wall=${event.wallDuration}ms" +
            (event.msg?.let { " firstMsg=$it" } ?: "")

        MessageEventType.IDLE -> pad("IDLE") +
            "count=${event.count} wall=${event.wallDuration}ms"

        MessageEventType.SLOW, MessageEventType.COMPONENT -> pad(event.type.name) +
            "msgId=${event.messageId} count=${event.count} " +
            "cpu=${event.cpuDuration}ms wall=${event.wallDuration}ms" +
            (event.msg?.let { " msg=$it" } ?: "")
    }

    private fun StringBuilder.appendPendingQueue(snapshot: AnrSnapshot) {
        appendLine("--- pending queue (${snapshot.pendingQueue.size}) ---")
        snapshot.pendingQueue.forEach { item ->
            if (item.isBarrier) {
                appendLine("  when=${item.whenRelative}ms  BARRIER")
            } else {
                appendLine(
                    "  when=${item.whenRelative}ms  target=${item.targetClass} " +
                        "what=${item.what}" + (item.callbackClass?.let { " cb=$it" } ?: "")
                )
            }
        }
    }

    private fun StringBuilder.appendThreads(snapshot: AnrSnapshot) {
        snapshot.resolveThreads().forEachIndexed { index, thread ->
            appendLine(
                "--- thread[$index] ${thread.name} java=${thread.javaState} " +
                    "proc=${thread.procState ?: "?"} " +
                    "schedWait=${thread.schedRunnableWait}ns" +
                    (if (thread.boundMessageId != 0L) " boundMsg=${thread.boundMessageId}" else "") +
                    " ---"
            )
            thread.stack.take(STACK_LIMIT).forEach { frame ->
                appendLine("    at ${frame.removePrefix("at ")}")
            }
            if (thread.stack.size > STACK_LIMIT) {
                appendLine("    ... ${thread.stack.size - STACK_LIMIT} more")
            }
        }
    }

    private fun pad(kind: String): String = kind.padEnd(KIND_WIDTH) + " | "

    private const val STACK_LIMIT = 30
}

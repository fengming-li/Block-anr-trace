package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrState
import com.anr.trace.BlockBatch
import com.anr.trace.CurrentMessage
import com.anr.trace.EventMeta
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType
import com.anr.trace.reportEvent
import com.anr.trace.stack.BlockMethodTrace
import com.anr.trace.stack.BlockMethodTraceAnalyzer
import com.anr.trace.stack.BlockStackBuffer
import com.anr.trace.stack.StackSample

/**
 * 将多个普通 BLOCK 压平成一个批文件。messages 按 seq 合并且只保留尚未落盘的记录，
 * 栈内容去重，采样保持原始顺序
 * message也会在这里去重，
 * [StackSample.boundMessageId] 直接关联 [MessageEvent.messageId]。
 * 该操作只在批次 flush 时执行，不进入消息分发、卡顿判定或补抓热路径。
 */
internal object BlockBatchBuilder {

    fun build(
        batchId: String,
        createdWallTime: Long,
        events: List<AnrEvent>,
        afterMessageSeqExclusive: Long,
    ): BlockBatch {
        //合并历史消息时间线
        val messagesBySeq = HashMap<Long, MessageEvent>()
        //	合并卡顿时正在执行的消息
        val currentMessagesById = LinkedHashMap<Long, CurrentMessage>()
        //	合并完整堆栈及每次采样记录
        val samples = BlockStackBuffer()

        val methodTraces = ArrayList<BlockMethodTrace>()
        events.forEach { event ->
            event.snapshots.forEach { snapshot ->
                snapshot.messages.forEach { message ->
                    if (message.seq > afterMessageSeqExclusive && !message.isPendingWindow()) {
                        messagesBySeq[message.seq] = message
                    }
                }
                snapshot.currentMessage?.let { current ->
                    if (current.messageId != 0L) currentMessagesById[current.messageId] = current
                }
                // 合批只重映射栈 ID，线程 ID 沿用内存采样值，各事件独立分析。
                val offset = samples.size
                val batchStackIds = samples.append(snapshot)
                if (event.state == AnrState.BLOCK) {
                    methodTraces.addAll(BlockMethodTraceAnalyzer.analyze(
                        snapshot.stackTable, snapshot.samples, offset, batchStackIds,
                    ))
                }
            }
        }
        return BlockBatch(
            batchId = batchId,
            processName = events.firstOrNull()?.processName.orEmpty(),
            createdWallTime = createdWallTime,
            // 同一批次来自同一进程，按事件保留页面和前后台，避免后一次覆盖前一次。
            meta = batchMeta(events),
            events = events.filter { it.state == AnrState.BLOCK }.map { it.reportEvent() },
            messages = messagesBySeq.values.sortedBy(MessageEvent::seq),
            currentMessages = currentMessagesById.values.toList(),
            stackTable = samples.stackTable(),
            samples = samples.samples(),
            methodTraces = methodTraces,
        )
    }

    private fun batchMeta(events: List<AnrEvent>): EventMeta {
        val first = events.firstOrNull()?.meta ?: return EventMeta()
        // 混合批次不能用首条事件的构建信息代表整批。
        val sameType = events.all { it.meta.buildType == first.buildType }
        val sameVersion = events.all {
            it.meta.versionName == first.versionName && it.meta.versionCode == first.versionCode
        }
        return first.copy(
            buildType = if (sameType) first.buildType else "unknown",
            versionName = if (sameVersion) first.versionName else "unknown",
            versionCode = if (sameVersion) first.versionCode else 0L,
        )
    }

    /** 未关闭 WINDOW 的 seq 会被后续完整记录复用，不能提前持久化并推进游标。 */
    private fun MessageEvent.isPendingWindow(): Boolean =
        type == MessageEventType.WINDOW && messageId == 0L
}

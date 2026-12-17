package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.MessageEvent
import com.anr.trace.asReport
import com.anr.trace.stack.BlockMethodTraceAnalyzer
import com.anr.trace.utils.AnrLog
import com.anr.trace.writeTo
import java.io.File
import java.util.UUID
import java.util.concurrent.ScheduledFuture

/**
 * 普通 BLOCK 在固定窗口内合批，ANR 确认的 BLOCK 单独保存。
 * 批次、定时器和写入游标只在同一个存储线程访问，检测线程仅提交任务。
 */
internal class BlockEventStorage(
    private val config: AnrMonitorConfig,
    private val queue: EventStorageQueue,
    private val directory: () -> File,
    private val log: (String) -> Unit = AnrLog::v,
) {
    private val pendingBlocks = PendingBlockBatch()
    private val persistedMessageSeq = PersistedMessageSeqCursor()
    private var pendingFlush: ScheduledFuture<*>? = null
    private var savedOrdinaryEventsThisLaunch = 0

    /** 延迟报告独立写盘，和按窗口合批的普通 BLOCK 共享启动配额。 */
    fun enqueueOrdinary(event: AnrEvent): Boolean = queue.submit {
        if (savedOrdinaryEventsThisLaunch + pendingBlocks.size >= config.maxEventsPerLaunch) {
            log("BLOCK dropped by launch quota")
            return@submit
        }
        if (event.queueDelay != null) {
            if (writeSingleBlock(event)) savedOrdinaryEventsThisLaunch++
        } else if (pendingBlocks.add(event)) {
            scheduleBatchFlush()
        }
    }

    /** 确认时优先保存当前 BLOCK，再提前写出等待中的普通批次。 */
    fun enqueueImmediate(event: AnrEvent): Boolean = queue.submit {
        cancelBatchFlush()
        writeSingleBlock(event)
        flushPendingBatch()
    }

    /** 关闭任务排在已接受的写入之后，避免丢掉最后一个未到期的批次。 */
    fun flushOnClose() {
        cancelBatchFlush()
        flushPendingBatch()
    }

    // ---- 批次定时调度 ----

    private fun scheduleBatchFlush() {
        pendingFlush = runCatching {
            queue.schedule(config.blockBatchWindowMs) {
                pendingFlush = null
                flushPendingBatch()
            }
        }.getOrElse {
            log("BLOCK batch schedule failed: ${it.javaClass.simpleName}")
            null
        }
        // 关闭时由队尾统一刷新，避免抢在已入队的确认 BLOCK 前写盘或拆散同一批次。
        if (pendingFlush == null && !queue.closed) flushPendingBatch()
    }

    private fun cancelBatchFlush() {
        pendingFlush?.cancel(false)
        pendingFlush = null
    }

    // ---- 单条与批次落盘 ----

    private fun writeSingleBlock(event: AnrEvent): Boolean = runCatching {
        // 独立 BLOCK 在存储线程完成栈顶分析，检测线程只交接采样。
        val report = BlockMethodTraceAnalyzer.enrich(event).asReport()
        val file = if (event.queueDelay != null) report.writeAtomically(directory()) else report.writeTo(directory())
        log("event saved immediately: ${file.name}, size=${file.length()}")
        true
    }.getOrElse {
        log("event save failed: ${it.javaClass.simpleName}")
        false
    }

    private fun flushPendingBatch(): Boolean {
        val events = pendingBlocks.drain()
        return events.isEmpty() || runCatching {
            val batchId = UUID.randomUUID().toString()
            val batch = BlockBatchBuilder.build(
                batchId = batchId,
                createdWallTime = System.currentTimeMillis(),
                events = events,
                afterMessageSeqExclusive = persistedMessageSeq.lastPersistedSeq,
            )
            val file = batch.writeTo(directory())
            persistedMessageSeq.onWriteResult(batch.messages, saved = true)
            savedOrdinaryEventsThisLaunch += events.size
            log("BLOCK batch saved: ${file.name}, events=${events.size}, size=${file.length()}")
            true
        }.getOrElse {
            persistedMessageSeq.onWriteResult(batchMessages = emptyList(), saved = false)
            log("BLOCK batch save failed: ${it.javaClass.simpleName}")
            false
        }
    }
}

/** 本次进程已成功写入普通 BLOCK 批文件的最大消息 seq；仅成功写入后推进。 */
internal class PersistedMessageSeqCursor {
    var lastPersistedSeq: Long = -1L
        private set

    fun onWriteResult(batchMessages: List<MessageEvent>, saved: Boolean) {
        if (!saved) return
        val lastSeq = batchMessages.lastOrNull()?.seq ?: return
        if (lastSeq > lastPersistedSeq) lastPersistedSeq = lastSeq
    }
}

/** 只保存已完成的不可变事件；返回值表示本次 add 是否需要启动新的固定窗口。 */
internal class PendingBlockBatch {
    private val events = ArrayList<AnrEvent>()

    val size: Int get() = events.size

    fun add(event: AnrEvent): Boolean {
        val shouldSchedule = events.isEmpty()
        events.add(event)
        return shouldSchedule
    }

    fun drain(): List<AnrEvent> {
        if (events.isEmpty()) return emptyList()
        val drained = events.toList()
        events.clear()
        return drained
    }
}

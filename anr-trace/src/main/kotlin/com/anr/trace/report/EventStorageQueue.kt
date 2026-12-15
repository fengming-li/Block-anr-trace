package com.anr.trace.report

import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** BLOCK 和历史 ANR 共用存储线程。锁只保护提交和关闭顺序，执行任务时不持锁。 */
internal class EventStorageQueue {
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "anr-event-storage").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }

    @Volatile
    var closed = false
        private set

    /** true 仅代表队列接受，不代表文件已经写入。 */
    @Synchronized
    fun submit(task: () -> Unit): Boolean {
        if (closed) return false
        executor.execute(task)
        return true
    }

    /** 每次只排一条历史记录，让已排队的 BLOCK 和到期的批次先执行。 */
    fun <T> submitHistory(items: Iterator<T>, collect: (T) -> Unit) {
        if (closed || !items.hasNext()) return
        submit {
            // 关闭时只保留已接受的 BLOCK，不再读取可在下次启动重试的历史记录。
            if (closed) return@submit
            try {
                collect(items.next())
            } finally {
                submitHistory(items, collect)
            }
        }
    }

    @Synchronized
    fun schedule(delayMillis: Long, task: () -> Unit): ScheduledFuture<*>? {
        if (closed) return null
        return executor.schedule(task, delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun close(flush: () -> Unit) {
        if (closed) return
        closed = true
        // 最终 flush 排在已接受事件之后；shutdownNow 会丢掉尚未写入的确认 BLOCK。
        executor.execute(flush)
        executor.shutdown()
    }
}

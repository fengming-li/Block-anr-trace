package com.anr.trace.anr

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 原始 trace 可能很大，最多读取配置上限加一个判定字节，不无界 readText。 */
//read:应用启动获取历史的exit-info信息. 获取进程被退出的🧍‍♂各个线程状态
internal object HistoricalTraceReader {
    const val HARD_MAX_BYTES = 4 * 1024 * 1024

    fun read(
        maxBytes: Int,
        cancelled: () -> Boolean = { false },
        open: () -> InputStream?,
    ): HistoricalTrace {
        val limit = maxBytes.coerceIn(1, HARD_MAX_BYTES)
        val bytes = ByteArrayOutputStream(minOf(limit, 8192))
        return try {
            // 回捞和 BLOCK 共用线程，停止回捞时不能中断仍需落盘的 BLOCK。
            if (cancelled()) return HistoricalTrace("UNAVAILABLE", maxBytes = limit)
            val input = open() ?: return HistoricalTrace("UNAVAILABLE", maxBytes = limit)
            var truncated = false
            input.use {
                val buffer = ByteArray(minOf(limit, 8192))
                while (bytes.size() < limit) {
                    if (cancelled()) return HistoricalTrace("UNAVAILABLE", maxBytes = limit)
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val count = it.read(buffer, 0, minOf(buffer.size, limit - bytes.size()))
                    if (count < 0) break
                    if (count == 0) {
                        val single = it.read()
                        if (single < 0) break
                        bytes.write(single)
                    } else {
                        bytes.write(buffer, 0, count)
                    }
                }
                if (cancelled()) return HistoricalTrace("UNAVAILABLE", maxBytes = limit)
                if (bytes.size() == limit) truncated = it.read() != -1
            }
            HistoricalTrace(
                status = when {
                    truncated -> "TRUNCATED"
                    bytes.size() == 0 -> "UNAVAILABLE"
                    else -> "COMPLETE"
                },
                text = bytes.toString(Charsets.UTF_8.name()).takeIf { it.isNotEmpty() },
                capturedBytes = bytes.size(),
                maxBytes = limit,
            )
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            HistoricalTrace(
                status = "ERROR",
                text = bytes.toString(Charsets.UTF_8.name()).takeIf { it.isNotEmpty() },
                capturedBytes = bytes.size(),
                maxBytes = limit,
                error = error.javaClass.simpleName,
            )
        }
    }
}

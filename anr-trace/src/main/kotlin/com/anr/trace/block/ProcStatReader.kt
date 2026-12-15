package com.anr.trace.block

import java.io.File
import java.util.StringTokenizer

/** 每次采样读取线程状态和两项累计调度时间，便于比较相邻采样的运行和就绪等待增量。 */
//read- 线程状态
internal object ProcStatReader {

    internal data class ThreadProcInfo(
        val state: String? = null,
        val schedRunning: Long = 0L,
        val schedRunnableWait: Long = 0L,
    )

    fun read(tid: Int): ThreadProcInfo {
        // 两份文件独立读取，一项不可用时仍保留另一项的有效数据。
        val stat = runCatching { File("/proc/self/task/$tid/stat").readText() }.getOrNull()
        val sched = runCatching { File("/proc/self/task/$tid/schedstat").readText() }.getOrNull()
        return parse(stat, sched)
    }

    internal fun parse(stat: String?, sched: String?): ThreadProcInfo {
        // 线程名可能含空格和括号，只取最后一个右括号后的状态，避免拆分整行统计字段。
        val state = stat?.substringAfterLast(')', "")?.trimStart()?.firstOrNull()?.toString()
        // 只取运行和就绪等待时间，不解析后续计数。
        val fields = StringTokenizer(sched.orEmpty())
        fun nextTime(): Long = if (fields.hasMoreTokens()) fields.nextToken().toLongOrNull() ?: 0L else 0L
        return ThreadProcInfo(state, schedRunning = nextTime(), schedRunnableWait = nextTime())
    }
}

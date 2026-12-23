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
        return parse(stat, schedstatText(tid))
    }

    private fun schedstatText(tid: Int): String? =
        runCatching { File("/proc/self/task/$tid/schedstat").readText() }.getOrNull()

    fun readScheduling(tid: Int): ThreadProcInfo? = parseScheduling(schedstatText(tid))

    /** 差值计算需要两个有效计数；文件不可读或字段缺失时不能用零代替。 */
    internal fun parseScheduling(sched: String?): ThreadProcInfo? {
        val fields = StringTokenizer(sched ?: return null)
        val running = fields.nextTime() ?: return null
        val waiting = fields.nextTime() ?: return null
        if (running < 0L || waiting < 0L) return null
        return ThreadProcInfo(schedRunning = running, schedRunnableWait = waiting)
    }

    internal fun parse(stat: String?, sched: String?): ThreadProcInfo {
        // 线程名可能含空格和括号，只取最后一个右括号后的状态，避免拆分整行统计字段。
        val state = stat?.substringAfterLast(')', "")?.trimStart()?.firstOrNull()?.toString()
        // 只取运行和就绪等待时间，不解析后续计数。
        val fields = StringTokenizer(sched.orEmpty())
        return ThreadProcInfo(state, schedRunning = fields.nextTime() ?: 0L, schedRunnableWait = fields.nextTime() ?: 0L)
    }

    private fun StringTokenizer.nextTime(): Long? = if (hasMoreTokens()) nextToken().toLongOrNull() else null
}

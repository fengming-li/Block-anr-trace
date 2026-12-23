package com.anr.trace.block

import android.os.Process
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

    internal data class SchedulingContext(
        val nice: Int?,
        val cgroup: String?,
        val cpusAllowed: String?,
    )

    fun read(tid: Int): ThreadProcInfo {
        // 两份文件独立读取，一项不可用时仍保留另一项的有效数据。
        val stat = runCatching { File("/proc/self/task/$tid/stat").readText() }.getOrNull()
        return parse(stat, schedstatText(tid))
    }

    private fun schedstatText(tid: Int): String? =
        runCatching { File("/proc/self/task/$tid/schedstat").readText() }.getOrNull()

    fun readScheduling(tid: Int): ThreadProcInfo? = parseScheduling(schedstatText(tid))

    /** 只在迟到事件中读取，不增加常规采样和基线刷新的开销。 */
    fun readSchedulingContext(tid: Int): SchedulingContext {
        val task = File("/proc/self/task/$tid")
        return SchedulingContext(
            nice = runCatching { Process.getThreadPriority(tid) }.getOrNull(),
            cgroup = runCatching { File(task, "cgroup").useLines(block = ::parseCpuGroup) }.getOrNull(),
            cpusAllowed = runCatching { File(task, "status").useLines(block = ::parseCpusAllowed) }.getOrNull(),
        )
    }

    internal fun parseCpuGroup(lines: Sequence<String>): String? {
        var cpuset: String? = null
        var unified: String? = null
        for (line in lines) {
            val parts = line.split(':', limit = 3)
            if (parts.size != 3 || !parts[2].startsWith('/')) continue
            val controllers = parts[1].split(',')
            when {
                "cpu" in controllers -> return parts[2]
                "cpuset" in controllers -> cpuset = parts[2]
                parts[0] == "0" && parts[1].isEmpty() -> unified = parts[2]
            }
        }
        return cpuset ?: unified
    }

    internal fun parseCpusAllowed(lines: Sequence<String>): String? =
        lines.firstOrNull { it.startsWith("Cpus_allowed_list:") }
            ?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }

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

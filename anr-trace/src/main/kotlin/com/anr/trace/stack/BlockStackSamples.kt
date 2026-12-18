package com.anr.trace.stack

import androidx.annotation.Keep
import com.anr.trace.AnrSnapshot
import com.anr.trace.BlockBatch
import com.anr.trace.ThreadSnapshot

/** ID 仅在所属快照或批次内有效；帧保持原始栈顶到栈底顺序，不删除行号。 */
@Keep
data class StackTableEntry(
    val stackId: Int,
    val frames: List<String>,
)

/** 每次采样独立保留时间、消息和线程状态；重复栈只共享 [stackId]。 */
@Keep
data class StackSample(
    val stackId: Int,
    /** 采集和分析时记录线程 ID，精简报告中省略此值时回放为 0。 */
    val tid: Int,
    val name: String,
    val javaState: String,
    val procState: String? = null,
    val schedRunning: Long = 0L,
    val schedRunnableWait: Long = 0L,
    val boundMessageId: Long = 0L,
    val captureUptime: Long? = null,
    val captureWallTime: Long? = null,
    /** postAtTime 的目标时刻；不等于这条消息开始的时刻。 */
    val timeoutDueUptime: Long? = null,
    /** 同一次 handleTimeout 的入口时刻；非 timeout 样本和旧报告没有该字段。 */
    val timeoutEnteredUptime: Long? = null,
) {
    // Gson 读精简样本时需初始化缺失的主线程名，避免 copy 或还原时收到 null。
    private constructor() : this(0, 0, "main", "UNKNOWN")

    internal fun resolve(entry: StackTableEntry): ThreadSnapshot = ThreadSnapshot(
        tid = tid, name = name, javaState = javaState, procState = procState,
        schedRunning = schedRunning,
        schedRunnableWait = schedRunnableWait,
        stack = entry.frames, boundMessageId = boundMessageId,
        captureUptime = captureUptime, captureWallTime = captureWallTime,
        timeoutDueUptime = timeoutDueUptime, timeoutEnteredUptime = timeoutEnteredUptime,
    )
}

/** 按需还原每次采样的完整线程堆栈视图；帧列表共享字典，不复制或展开所有栈。 */
fun AnrSnapshot.resolveThreads(): List<ThreadSnapshot> {
    require(stackEncoding == BlockStackBuffer.ENCODING)
    return resolveSamples(stackTable, samples)
}

fun BlockBatch.resolveThreads(): List<ThreadSnapshot> =
    resolveSamples(stackTable, samples)

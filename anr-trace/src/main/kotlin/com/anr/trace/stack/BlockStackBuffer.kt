package com.anr.trace.stack

import com.anr.trace.AnrSnapshot
import com.anr.trace.ThreadSnapshot
import java.util.Collections

/** 单线程持有；只保存唯一帧列表和轻量样本，不保留原始 ThreadSnapshot。 */
internal class BlockStackBuffer {
    private val ids = HashMap<List<String>, Int>()
    private val entries = ArrayList<StackTableEntry>()
    private val observations = ArrayList<StackSample>()
    val size: Int get() = observations.size

    fun add(thread: ThreadSnapshot, timeoutDueUptime: Long? = thread.timeoutDueUptime,
            timeoutEnteredUptime: Long? = thread.timeoutEnteredUptime) {
        val id = intern(thread.stack)
        observations.add(StackSample(
            stackId = id, tid = thread.tid, name = thread.name,
            javaState = thread.javaState, procState = thread.procState,
            schedRunning = thread.schedRunning,
            schedRunnableWait = thread.schedRunnableWait,
            boundMessageId = thread.boundMessageId,
            captureUptime = thread.captureUptime, captureWallTime = thread.captureWallTime,
            timeoutDueUptime = timeoutDueUptime, timeoutEnteredUptime = timeoutEnteredUptime,
        ))
    }

    /**
     * 栈的合并，确实有意思。
     */
    fun append(snapshot: AnrSnapshot): Map<Int, Int> {
        require(snapshot.stackEncoding == ENCODING)
        // 不同事件的局部 ID 可能相同；批次只按内容合并并重新映射，不能直接拼接引用。
        val remapped = snapshot.stackTable.associate { it.stackId to intern(it.frames) }
        snapshot.samples.forEach { sample ->
            observations.add(sample.copy(stackId = requireNotNull(remapped[sample.stackId])))
        }
        return remapped
    }

    fun stackTable(): List<StackTableEntry> = immutableCopy(entries)

    fun samples(): List<StackSample> = immutableCopy(observations)

    fun snapshot(base: AnrSnapshot): AnrSnapshot = base.copy(
        stackEncoding = ENCODING,
        stackTable = stackTable(), samples = samples(),
    )

    private fun intern(frames: List<String>): Int {
        ids[frames]?.let { return it }
        val id = entries.size + 1
        // 只复制新栈的引用列表，隔离调用方修改；重复栈的临时列表不进入保留集合。
        val retained = immutableCopy(frames)
        entries.add(StackTableEntry(id, retained))
        ids[retained] = id
        return id
    }

    companion object {
        const val ENCODING = "DICTIONARY_V1"

        private fun <T> immutableCopy(values: List<T>): List<T> =
            Collections.unmodifiableList(ArrayList(values))
    }
}

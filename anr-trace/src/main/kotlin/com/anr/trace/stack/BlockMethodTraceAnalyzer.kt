package com.anr.trace.stack

import com.anr.trace.AnrEvent
import com.anr.trace.AnrState

/** 落盘时只提取连续命中的栈顶，完整调用链仍可通过字典回查。 */

//端上对栈顶的方法进行估时计算.
internal object BlockMethodTraceAnalyzer {

    fun enrich(event: AnrEvent): AnrEvent {
        if (event.state != AnrState.BLOCK) return event
        return event.copy(snapshots = event.snapshots.map { snapshot ->
            require(snapshot.stackEncoding == BlockStackBuffer.ENCODING)
            // 内存采样已保留线程 ID，生成方法窗口时只使用原始采样数据。
            snapshot.copy(methodTraces = analyze(snapshot.stackTable, snapshot.samples))
        })
    }

    fun analyze(
        stackTable: List<StackTableEntry>,
        samples: List<StackSample>,
        sampleOffset: Int = 0,
        batchStackIds: Map<Int, Int> = emptyMap(),
    ): List<BlockMethodTrace> {
        val stacks = stackTable.associate { entry ->
            val top = entry.frames.firstOrNull()
            val stack = if (top == null || top.substringBefore('(').isBlank()) null else {
                StackTop(batchStackIds[entry.stackId] ?: entry.stackId, top)
            }
            entry.stackId to stack
        }
        val result = ArrayList<BlockMethodTrace>()
        var window: Window? = null
        samples.forEachIndexed { index, sample ->
            val time = sample.captureUptime
            val stack = stacks[sample.stackId]
            // 缺失样本、消息或线程切换以及非递增时间都会打断连续性，不能跨过缺口估算。
            if (time == null || time < 0 || sample.boundMessageId <= 0 || sample.tid <= 0 || stack == null) {
                window?.let { result.add(it.build()) }
                window = null
                return@forEachIndexed
            }
            val point = Point(index + sampleOffset, time, stack)
            val current = window
            if (current == null || !current.accepts(sample, time)) {
                current?.let { result.add(it.build()) }
                window = Window(sample.boundMessageId, sample.tid, point)
            } else {
                current.add(point)
            }
        }
        window?.let { result.add(it.build()) }
        return result
    }

    private class StackTop(val id: Int, val frame: String)
    private class Point(val index: Int, val time: Long, val stack: StackTop)

    private class Window(
        private val messageId: Long,
        private val threadId: Int,
        private val first: Point,
    ) {
        private var segmentStart = first
        private val methods = ArrayList<SampledMethodTrace>()
        private var last = first

        fun accepts(sample: StackSample, time: Long): Boolean =
            sample.boundMessageId == messageId && sample.tid == threadId && time > last.time

        fun add(point: Point) {
            // 字典已区分调用方和行号，比较栈 ID 即可避免合并不同调用路径下的同名栈顶。
            if (point.stack.id != last.stack.id) {
                finishSegment()
                segmentStart = point
            }
            last = point
        }

        private fun finishSegment() {
            // 单次命中没有可测间隔。栈顶切换前的空档也不能全算给上一个方法。
            if (segmentStart.index == last.index) return
            methods.add(SampledMethodTrace(
                stackId = segmentStart.stack.id,
                frameIndex = 0,
                frame = segmentStart.stack.frame,
                firstSample = segmentStart.index,
                lastSample = last.index,
                sampleCount = last.index - segmentStart.index + 1,
                duration = last.time - segmentStart.time,
            ))
        }

        fun build(): BlockMethodTrace {
            // 窗口在末次实际采样处收口，未观测区间不计入方法耗时。
            finishSegment()
            return BlockMethodTrace(
                messageId = messageId,
                threadId = threadId,
                sampleStartUptime = first.time,
                sampleDuration = last.time - first.time,
                firstSample = first.index,
                sampleCount = last.index - first.index + 1,
                methodTrace = methods,
            )
        }
    }
}

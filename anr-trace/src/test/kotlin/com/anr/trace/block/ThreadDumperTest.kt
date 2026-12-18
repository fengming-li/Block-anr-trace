package com.anr.trace.block

import com.anr.trace.AnrMonitorConfig
import com.anr.trace.SnapshotReason
import com.anr.trace.stack.BlockStackBuffer
import com.anr.trace.stack.resolveThreads
import com.anr.trace.timeline.MainThreadTimeline
import org.junit.Assert.assertEquals
import org.junit.Test

class ThreadDumperTest {
    private val mainStack = arrayOf(StackTraceElement("MainWork", "run", "MainWork.kt", 42))
    private var frames = mainStack
    private val proc = ProcStatReader.ThreadProcInfo("S", schedRunning = 13, schedRunnableWait = 14)
    private var mainReads = 0
    private var procReads = 0
    private val main = object : Thread("test-main") {
        override fun getStackTrace(): Array<StackTraceElement> {
            mainReads++
            return frames
        }
    }

    private fun dumper() = ThreadDumper(
        mainThread = main,
        pid = 123,
        readProc = { tid ->
            assertEquals(123, tid)
            procReads++
            proc
        },
        uptimeMillis = { 100L },
        wallTimeMillis = { 1_000L },
    )

    @Test
    fun `proc state and scheduling times survive missing files independently`() {
        val stat = "31365 (main ) worker) S 1 2 3"
        val sched = "16953975485 1207056172 5290\n"
        val expected = ProcStatReader.ThreadProcInfo("S", 16953975485L, 1207056172L)
        assertEquals(expected, ProcStatReader.parse(stat, sched))
        assertEquals(expected.copy(state = null), ProcStatReader.parse(null, sched))
        assertEquals(ProcStatReader.ThreadProcInfo("S"), ProcStatReader.parse(stat, null))
        assertEquals(ProcStatReader.ThreadProcInfo(), ProcStatReader.parse(null, null))
    }

    @Test
    fun `single main read preserves main metadata`() {
        val first = dumper().dumpMainThread(boundMessageId = 7)

        assertEquals(1, mainReads)
        assertEquals(1, procReads)
        assertEquals(123, first.tid)
        assertEquals("test-main", first.name)
        assertEquals(main.state.name, first.javaState)
        assertEquals("S", first.procState)
        assertEquals(13L, first.schedRunning)
        assertEquals(14L, first.schedRunnableWait)
        assertEquals(7L, first.boundMessageId)
        assertEquals(listOf("at MainWork.run(MainWork.kt:42)"), first.stack)
        assertEquals(100L, first.captureUptime)
        assertEquals(1_000L, first.captureWallTime)
    }

    @Test
    fun `main only never enumerates other threads`() {
        val snapshot = dumper().dumpMainThread(boundMessageId = 8)

        assertEquals("test-main", snapshot.name)
        assertEquals(1, mainReads)
        assertEquals(8L, snapshot.boundMessageId)
        assertEquals(100L, snapshot.captureUptime)
        assertEquals(1_000L, snapshot.captureWallTime)
    }

    @Test
    fun `first capture adds exactly one main sample without a thread limit`() {
        val config = AnrMonitorConfig()
        val timeline = MainThreadTimeline(config) { 0L }
        timeline.onDispatchStart("work", 10)
        val capturer = SnapshotCapturer(config, timeline, dumper()) { 100L }
        val samples = BlockStackBuffer()
        val initial = capturer.capture(SnapshotReason.BLOCK_SUSPECT, samples, 80L, 95L)
        assertEquals(80L, samples.samples().single().timeoutDueUptime)
        assertEquals(95L, samples.samples().single().timeoutEnteredUptime)
        assertEquals(1, samples.size)
        assertEquals(1, mainReads)
        assertEquals(1, procReads)
        assertEquals(90L, initial.currentMessage?.elapsed)
        assertEquals(1L, samples.samples().single().boundMessageId)
        assertEquals(0, initial.samples.size)
        samples.add(capturer.captureMainStackOnly())
        val merged = BlockSnapshotMerger.merge(initial, samples)
        assertEquals(2, mainReads)
        assertEquals(2, merged.samples.size)
        assertEquals(1, merged.stackTable.size)
        assertEquals(listOf("test-main", "test-main"), merged.resolveThreads().map { it.name })
    }

    @Test
    fun `main remains present when message identity is unknown or invalid`() {
        listOf(0L, -1L, Long.MIN_VALUE).forEach { id ->
            val sample = dumper().dumpMainThread(id)
            assertEquals("test-main", sample.name)
            assertEquals(id, sample.boundMessageId)
        }
    }

    @Test
    fun `empty main frames do not add other threads to the buffer`() {
        frames = emptyArray()
        val samples = BlockStackBuffer()
        samples.add(dumper().dumpMainThread(7))
        assertEquals(1, samples.size)
        assertEquals(123, samples.samples().single().tid)
        assertEquals(emptyList<String>(), samples.stackTable().single().frames)
    }

    @Test
    fun `empty main stack does not trigger duplicate capture`() {
        frames = emptyArray()
        val sample = dumper().dumpMainThread()
        assertEquals(1, mainReads)
        assertEquals(emptyList<String>(), sample.stack)
        assertEquals(123, sample.tid)
    }

    @Test
    fun `unavailable scheduling information preserves main stack and message binding`() {
        val sample = ThreadDumper(main, 123, { ProcStatReader.ThreadProcInfo() }, { 100 }, { 1_000 })
            .dumpMainThread(boundMessageId = 9)
        assertEquals(1, mainReads)
        assertEquals(9L, sample.boundMessageId)
        assertEquals(listOf("at MainWork.run(MainWork.kt:42)"), sample.stack)
    }

    @Test
    fun `missing main frames do not prevent later main samples`() {
        val dumper = dumper()
        frames = emptyArray()
        val initial = dumper.dumpMainThread(10)
        frames = mainStack
        val next = dumper.dumpMainThread(10)
        assertEquals(2, mainReads)
        assertEquals(10L, initial.boundMessageId)
        assertEquals(initial.boundMessageId, next.boundMessageId)
        assertEquals(listOf("at MainWork.run(MainWork.kt:42)"), next.stack)
    }
}

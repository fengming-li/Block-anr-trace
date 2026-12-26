package com.anr.trace.timeline

import com.anr.trace.AnrMonitorConfig
import com.anr.trace.CheckTimeSample
import com.anr.trace.MessageEventType
import com.anr.trace.QueueBlockReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 环形缓冲的正确性测试。
 *
 * 重点验证「按写入顺序返回」与「覆盖旧数据」两点，这是时间线能否正确还原的基础。
 */
class RingBufferTest {

    @Test
    fun `returns items in write order`() {
        val buffer = RingBuffer<Int>(4)
        buffer.write(1)
        buffer.write(2)
        buffer.write(3)

        assertEquals(listOf(1, 2, 3), buffer.snapshot())
    }

    @Test
    fun `empty buffer returns empty list`() {
        assertEquals(emptyList<Int>(), RingBuffer<Int>(4).snapshot())
    }

    @Test
    fun `overwrites oldest items when full`() {
        val buffer = RingBuffer<Int>(3)
        (1..5).forEach { buffer.write(it) }

        // 容量 3，写入 5 条后只应保留最近 3 条
        assertEquals(listOf(3, 4, 5), buffer.snapshot())
        assertEquals(5L, buffer.nextSeq)
    }

    @Test
    fun `limit returns most recent items`() {
        val buffer = RingBuffer<Int>(5)
        (1..5).forEach { buffer.write(it) }

        assertEquals(listOf(4, 5), buffer.snapshot(limit = 2))
    }

    @Test
    fun `next seq increases monotonically`() {
        val buffer = RingBuffer<String>(2)
        assertEquals(0L, buffer.nextSeq)
        buffer.write("a")
        assertEquals(1L, buffer.nextSeq)
        buffer.write("b")
        buffer.write("c")
        // 序号不因覆盖而回退，保证回捞后仍可排序
        assertEquals(3L, buffer.nextSeq)
    }

    @Test
    fun `clear resets state`() {
        val buffer = RingBuffer<Int>(2)
        buffer.write(1)
        buffer.clear()

        assertEquals(emptyList<Int>(), buffer.snapshot())
        assertEquals(0L, buffer.nextSeq)
        buffer.write(7)
        assertEquals(listOf(7), buffer.snapshot())
    }
}

private class TestThreadCpuClock(initialTime: Long) {
    var time: Long = initialTime
    var readCount: Int = 0
        private set

    fun read(): Long {
        readCount++
        return time
    }
}

/** Looper Printer 只识别边界，并把开始日志原样保存。 */
class DispatchLogBoundaryTest {

    @Test
    fun `recognizes start and end logs`() {
        assertTrue(DispatchLogBoundary.isStart(">>>>> Dispatching to android.os.Handler null: 1"))
        assertTrue(DispatchLogBoundary.isEnd("<<<<< Finished to android.os.Handler null"))
        assertFalse(DispatchLogBoundary.isStart("<<<<< Finished to android.os.Handler null"))
        assertFalse(DispatchLogBoundary.isStart("random log"))
    }

    @Test
    fun `slow message preserves raw printer content`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(slowMessageThresholdMs = 100L),
            cpuClock::read,
        )
        val raw = ">>>>> Dispatching to android.app.ActivityThread\$H null: 118"

        timeline.onDispatchStart(raw, startUptime = 1_000L)
        cpuClock.time = 180L
        timeline.onDispatchEnd(endUptime = 1_250L)

        val event = timeline.snapshotMessages().single()
        assertEquals(raw, event.msg)
        assertEquals(80L, event.cpuDuration)
        assertEquals(250L, event.wallDuration)
    }

    @Test
    fun `raw message with spaces is not interpreted`() {
        val cpuClock = TestThreadCpuClock(3L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(slowMessageThresholdMs = 1L),
            cpuClock::read,
        )
        val raw = ">>>>> Dispatching to android.os.Handler callback with args: 7"

        timeline.onDispatchStart(raw, startUptime = 10L)
        cpuClock.time = 4L
        timeline.onDispatchEnd(endUptime = 12L)

        assertEquals(raw, timeline.snapshotMessages().single().msg)
    }

    @Test
    fun `recognizes end log without what`() {
        assertTrue(DispatchLogBoundary.isEnd("<<<<< Finished to android.os.Handler null"))
    }

    @Test
    fun `unrelated log is not a dispatch boundary`() {
        assertFalse(DispatchLogBoundary.isStart("some other logging line"))
        assertFalse(DispatchLogBoundary.isEnd("some other logging line"))
    }
}

/** ActivityThread.H 组件消息识别必须兼容不同 Android Printer target 格式。 */
class ComponentMessageResolverTest {

    @Test
    fun `recognizes activity service receiver and provider message codes`() {
        val componentWhatValues = listOf(
            100, 101, 102, 103, 104, 105, 106, 107, 108, 109,
            112, 125, 126, 159, 160, // Activity
            113, // Receiver
            114, 115, 116, 121, 122, // Service
            145, // Provider
        )

        componentWhatValues.forEach { what ->
            val raw = ">>>>> Dispatching to android.app.ActivityThread\$H null: $what"
            assertTrue("what=$what should be component", ComponentMessageResolver.isComponentDispatch(raw))
        }
    }

    @Test
    fun `recognizes real Handler toString format`() {
        val raw =
            ">>>>> Dispatching to Handler (android.app.ActivityThread\$H) {1a2b3c} null: 114"

        assertTrue(ComponentMessageResolver.isComponentDispatch(raw))
    }

    @Test
    fun `does not classify unrelated ActivityThread message`() {
        val raw = ">>>>> Dispatching to android.app.ActivityThread\$H null: 118"

        assertFalse(ComponentMessageResolver.isComponentDispatch(raw))
    }

    @Test
    fun `does not classify same what from another Handler`() {
        val raw = ">>>>> Dispatching to Handler (com.example.WorkHandler) {1a2b3c} null: 114"

        assertFalse(ComponentMessageResolver.isComponentDispatch(raw))
    }

    @Test
    fun `rejects malformed or overflowing what`() {
        assertFalse(
            ComponentMessageResolver.isComponentDispatch(
                ">>>>> Dispatching to android.app.ActivityThread\$H null: not-a-number"
            )
        )
        assertFalse(
            ComponentMessageResolver.isComponentDispatch(
                ">>>>> Dispatching to android.app.ActivityThread\$H null: 999999999999999999"
            )
        )
    }
}

/** 独立消息按真实分发区间计时，CPU 沿用滚动采样。 */
class MessageEventDurationTest {

    @Test
    fun `records interval cpu and per-message wall independently`() {
        val cpuClock = TestThreadCpuClock(200L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(slowMessageThresholdMs = 100L),
            cpuClock::read,
        )
        timeline.onDispatchStart("raw-msg", startUptime = 1_000L)
        cpuClock.time = 320L
        timeline.onDispatchEnd(endUptime = 1_500L)

        val event = timeline.snapshotMessages().single()
        assertEquals(120L, event.cpuDuration)
        assertEquals(500L, event.wallDuration)
        assertEquals(1, event.count)
        assertEquals(MessageEventType.SLOW, event.type)
        assertEquals(2, cpuClock.readCount)
    }

    @Test
    fun `duration never becomes negative`() {
        val cpuClock = TestThreadCpuClock(50L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(slowMessageThresholdMs = 0L),
            cpuClock::read,
        )
        timeline.onDispatchStart("raw-msg", startUptime = 100L)
        cpuClock.time = 40L
        timeline.onDispatchEnd(endUptime = 90L)

        val event = timeline.snapshotMessages().single()
        assertEquals(0L, event.cpuDuration)
        assertEquals(0L, event.wallDuration)
    }

    @Test
    fun `window cpu and wall use same record interval`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(slowMessageThresholdMs = 1_000L, aggregateWindowMs = 100L),
            cpuClock::read,
        )
        timeline.onDispatchStart("first", startUptime = 1_000L)
        timeline.onDispatchEnd(endUptime = 1_040L)

        val pending = timeline.snapshotMessages().single()
        assertEquals("first", pending.msg)
        assertEquals(-1L, pending.cpuDuration)
        assertEquals(40L, pending.wallDuration)
        assertEquals(1, cpuClock.readCount)

        timeline.onDispatchStart("second", startUptime = 1_050L)
        cpuClock.time = 160L
        timeline.onDispatchEnd(endUptime = 1_110L)

        val event = timeline.snapshotMessages().single()
        assertEquals(MessageEventType.WINDOW, event.type)
        assertEquals(60L, event.cpuDuration)
        assertEquals(110L, event.wallDuration)
        assertEquals(1_000L, event.startUptime)
        assertEquals(2, event.count)
        assertEquals("first", event.msg)
        assertEquals(2, cpuClock.readCount)
    }

    @Test
    fun `idle closes window with cpu capped at window duration`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(idleThresholdMs = 100L),
            cpuClock::read,
        )
        timeline.onDispatchStart("first", startUptime = 1_000L)
        timeline.onDispatchEnd(endUptime = 1_070L)
        cpuClock.time = 176L
        timeline.onDispatchStart("next", startUptime = 1_200L)

        val window = timeline.snapshotMessages().first()
        assertEquals(MessageEventType.WINDOW, window.type)
        assertEquals(70L, window.wallDuration)
        assertEquals(70L, window.cpuDuration)
        assertEquals(2, cpuClock.readCount)
    }

    @Test
    fun `idle at threshold closes window and advances cpu baseline`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(
                slowMessageThresholdMs = 1_000L,
                idleThresholdMs = 100L,
                aggregateWindowMs = 1_000L,
            ),
            cpuClock::read,
        )
        timeline.onDispatchStart("first", startUptime = 1_000L)
        timeline.onDispatchEnd(endUptime = 1_040L)

        cpuClock.time = 130L
        timeline.onDispatchStart("second", startUptime = 1_140L)
        timeline.onDispatchEnd(endUptime = 1_160L)

        val events = timeline.snapshotMessages()
        assertEquals(
            listOf(MessageEventType.WINDOW, MessageEventType.IDLE, MessageEventType.WINDOW),
            events.map { it.type },
        )
        assertEquals(listOf(1, 0, 1), events.map { it.count })
        assertEquals(listOf("first", null, "second"), events.map { it.msg })
        assertEquals(30L, events[0].cpuDuration)
        assertEquals(40L, events[0].wallDuration)
        assertEquals(1_000L, events[0].startUptime)
        assertEquals(-1L, events[2].cpuDuration)
        assertEquals(20L, events[2].wallDuration)
        assertEquals(1_140L, events[2].startUptime)
        val idle = events[1]
        assertEquals(1_040L, idle.startUptime)
        assertEquals(100L, idle.wallDuration)
        assertEquals(0L, idle.cpuDuration)
        assertEquals(-2L, idle.messageId)
        assertNull(idle.msg)
        assertEquals(2, cpuClock.readCount)
    }

    @Test
    fun `gap below idle threshold remains part of same pending window`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(
                slowMessageThresholdMs = 1_000L,
                idleThresholdMs = 100L,
                aggregateWindowMs = 1_000L,
            ),
            cpuClock::read,
        )
        timeline.onDispatchStart("first", startUptime = 1_000L)
        timeline.onDispatchEnd(endUptime = 1_040L)
        timeline.onDispatchStart("second", startUptime = 1_139L)
        timeline.onDispatchEnd(endUptime = 1_159L)

        val event = timeline.snapshotMessages().single()
        assertEquals(MessageEventType.WINDOW, event.type)
        assertEquals(159L, event.wallDuration)
        assertEquals("first", event.msg)
        assertEquals(-1L, event.cpuDuration)
        assertEquals(2, event.count)
        assertEquals(1, cpuClock.readCount)
    }

    @Test
    fun `first dispatch establishes cpu baseline without creating idle event`() {
        val cpuClock = TestThreadCpuClock(50L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(idleThresholdMs = 100L),
            cpuClock::read,
        )

        timeline.onDispatchStart("first", startUptime = 10_000L)

        assertTrue(timeline.snapshotMessages().isEmpty())
        assertEquals(1, cpuClock.readCount)
    }

    @Test
    fun `slow message retains rolling cpu below its duration`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(
                slowMessageThresholdMs = 300L,
                idleThresholdMs = 1_000L,
                aggregateWindowMs = 1_000L,
            ),
            cpuClock::read,
        )
        timeline.onDispatchStart("ordinary", startUptime = 1_000L)
        timeline.onDispatchEnd(endUptime = 1_020L)

        timeline.onDispatchStart("slow", startUptime = 1_030L)
        cpuClock.time = 180L
        timeline.onDispatchEnd(endUptime = 1_530L)

        val events = timeline.snapshotMessages()
        assertEquals(listOf(MessageEventType.WINDOW, MessageEventType.SLOW), events.map { it.type })
        assertEquals(listOf(30L, 500L), events.map { it.wallDuration })
        assertEquals(listOf(1_000L, 1_030L), events.map { it.startUptime })
        assertEquals(-1L, events[0].cpuDuration)
        assertEquals(80L, events[1].cpuDuration)
        assertEquals(2, cpuClock.readCount)
    }

    @Test
    fun `slow message caps rolling cpu without changing the next baseline`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(slowMessageThresholdMs = 300L, aggregateWindowMs = 1_000L),
            cpuClock::read,
        )
        timeline.onDispatchStart("ordinary", startUptime = 1_000L)
        timeline.onDispatchEnd(endUptime = 1_093L)
        timeline.onDispatchStart("slow", startUptime = 1_093L)
        cpuClock.time = 553L
        timeline.onDispatchEnd(endUptime = 1_489L)
        timeline.onDispatchStart("next", startUptime = 1_489L)
        cpuClock.time = 573L
        timeline.onDispatchEnd(endUptime = 1_789L)

        val events = timeline.snapshotMessages()
        assertEquals(1_093L, events[1].startUptime)
        assertEquals(396L, events[1].wallDuration)
        assertEquals(396L, events[1].cpuDuration)
        assertEquals(20L, events[2].cpuDuration)
        assertEquals(3, cpuClock.readCount)
    }

    @Test
    fun `short component message flushes previous window and records independently`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(
                slowMessageThresholdMs = 1_000L,
                idleThresholdMs = 1_000L,
                aggregateWindowMs = 1_000L,
            ),
            cpuClock::read,
        )
        timeline.onDispatchStart("ordinary", startUptime = 1_000L)
        timeline.onDispatchEnd(endUptime = 1_020L)

        val componentRaw =
            ">>>>> Dispatching to Handler (android.app.ActivityThread\$H) {abc} null: 113"
        timeline.onDispatchStart(componentRaw, startUptime = 1_030L)
        cpuClock.time = 118L
        timeline.onDispatchEnd(endUptime = 1_035L)

        val events = timeline.snapshotMessages()
        assertEquals(listOf(MessageEventType.WINDOW, MessageEventType.COMPONENT), events.map { it.type })
        assertEquals("ordinary", events[0].msg)
        assertEquals(30L, events[0].wallDuration)
        assertEquals(-1L, events[0].cpuDuration)
        assertEquals(1_030L, events[1].startUptime)
        assertEquals(5L, events[1].wallDuration)
        assertEquals(5L, events[1].cpuDuration)
        assertEquals(2L, events[1].messageId)
        assertEquals(1, events[1].count)
        assertEquals(componentRaw, events[1].msg)
    }

    @Test
    fun `slow component keeps component type precedence`() {
        val cpuClock = TestThreadCpuClock(100L)
        val timeline = MainThreadTimeline(
            AnrMonitorConfig(slowMessageThresholdMs = 100L),
            cpuClock::read,
        )
        val componentRaw = ">>>>> Dispatching to android.app.ActivityThread\$H null: 145"

        timeline.onDispatchStart(componentRaw, startUptime = 1_000L)
        cpuClock.time = 200L
        timeline.onDispatchEnd(endUptime = 1_500L)

        val event = timeline.snapshotMessages().single()
        assertEquals(MessageEventType.COMPONENT, event.type)
        assertEquals(500L, event.wallDuration)
    }

    @Test
    fun `current message exposes raw msg without parsing`() {
        val cpuClock = TestThreadCpuClock(10L)
        val timeline = MainThreadTimeline(AnrMonitorConfig(), cpuClock::read)
        val raw = ">>>>> Dispatching to handler callback: 99"
        timeline.onDispatchStart(raw, startUptime = 1_000L)

        val current = timeline.currentMessage(nowUptime = 1_250L)
        assertEquals(raw, current?.msg)
        assertEquals(250L, current?.elapsed)
        assertEquals(1L, current?.messageId)
    }
}

/** CheckTime 样本的偏差计算测试。 */
class CheckTimeSampleTest {

    @Test
    fun `delta is difference between actual and expected`() {
        val sample = CheckTimeSample(
            seq = 0L,
            sampleUptime = 1_000L,
            expectedInterval = 300L,
            actualInterval = 950L,
        )

        assertEquals(650L, sample.delta)
    }

    @Test
    fun `delta never negative`() {
        val sample = CheckTimeSample(
            seq = 0L,
            sampleUptime = 1_000L,
            expectedInterval = 300L,
            actualInterval = 280L,
        )

        assertEquals(0L, sample.delta)
    }
}

/** Matrix queueBlocked 阈值的纯计算测试。 */
class QueueBlockedDecisionTest {

    @Test
    fun `foreground head overdue beyond threshold is blocked`() {
        val evidence = QueueDumper.evaluateHeadBlock(
            headWhen = 7_999L,
            now = 10_000L,
            foreground = true,
            foregroundThresholdMs = 2_000L,
            backgroundThresholdMs = 10_000L,
        )

        assertTrue(evidence.blocked)
        assertEquals(-2_001L, evidence.headDelayMillis)
        assertEquals(QueueBlockReason.BLOCKED, evidence.reason)
    }

    @Test
    fun `foreground head exactly at threshold is not blocked`() {
        val evidence = QueueDumper.evaluateHeadBlock(
            headWhen = 8_000L,
            now = 10_000L,
            foreground = true,
            foregroundThresholdMs = 2_000L,
            backgroundThresholdMs = 10_000L,
        )

        assertFalse(evidence.blocked)
        assertEquals(QueueBlockReason.NOT_BLOCKED, evidence.reason)
    }

    @Test
    fun `same delay is not blocked in background`() {
        val evidence = QueueDumper.evaluateHeadBlock(
            headWhen = 8_000L,
            now = 10_000L,
            foreground = false,
            foregroundThresholdMs = 2_000L,
            backgroundThresholdMs = 10_000L,
        )

        assertFalse(evidence.blocked)
        assertEquals(10_000L, evidence.thresholdMillis)
        assertEquals(QueueBlockReason.NOT_BLOCKED, evidence.reason)
    }

    @Test
    fun `zero when degrades instead of reporting blocked`() {
        val evidence = QueueDumper.evaluateHeadBlock(
            headWhen = 0L,
            now = 10_000L,
            foreground = true,
            foregroundThresholdMs = 2_000L,
            backgroundThresholdMs = 10_000L,
        )

        assertFalse(evidence.blocked)
        assertNull(evidence.headDelayMillis)
        assertEquals(QueueBlockReason.INVALID_WHEN, evidence.reason)
    }
}

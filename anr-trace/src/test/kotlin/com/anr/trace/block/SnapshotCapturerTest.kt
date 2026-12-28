package com.anr.trace.block

import com.anr.trace.AnrSnapshot
import com.anr.trace.CurrentMessage
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType
import com.anr.trace.SnapshotReason
import com.anr.trace.ThreadSnapshot
import com.anr.trace.stack.BlockStackBuffer
import com.anr.trace.stack.resolveThreads
import com.anr.trace.timeline.MainThreadTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test

class BlockSnapshotMergerTest {

    @Test
    fun `appends sampled stacks to first suspect snapshot without mutating input`() {
        val initialThread = ThreadSnapshot(
            tid = 1,
            name = "main-initial",
            javaState = "RUNNABLE",
            boundMessageId = 42L,
            captureUptime = 100L,
            captureWallTime = 1_000L,
        )
        val sampleOne = ThreadSnapshot(
            tid = 1,
            name = "main-sample-1",
            javaState = "RUNNABLE",
            boundMessageId = 42L,
            captureUptime = 400L,
            captureWallTime = 1_300L,
        )
        val sampleTwo = ThreadSnapshot(
            tid = 1,
            name = "main-sample-2",
            javaState = "RUNNABLE",
            boundMessageId = 42L,
            captureUptime = 700L,
            captureWallTime = 1_600L,
        )
        val initial = AnrSnapshot(
            reason = SnapshotReason.BLOCK_SUSPECT,
            captureUptime = 100L,
            captureWallTime = 1_000L,
        )

        val merged = BlockSnapshotMerger.merge(
            snapshot = initial,
            samples = BlockStackBuffer().apply {
                add(initialThread)
                add(sampleOne)
                add(sampleTwo)
            },
        )

        assertEquals(listOf("main-initial", "main-sample-1", "main-sample-2"), merged.resolveThreads().map { it.name })
        assertEquals(listOf(100L, 400L, 700L), merged.resolveThreads().map { it.captureUptime })
        assertEquals(listOf(1_000L, 1_300L, 1_600L), merged.resolveThreads().map { it.captureWallTime })
        assertTrue(initial.samples.isEmpty())
    }

    @Test
    fun `recovered messages replace frozen timeline while preserving suspect scene`() {
        val frozenMessage = MessageEvent(
            seq = 1L,
            type = MessageEventType.WINDOW,
            startUptime = 100L,
        )
        val recoveredMessage = MessageEvent(
            seq = 2L,
            type = MessageEventType.SLOW,
            startUptime = 200L,
            messageId = 42L,
            count = 1,
            wallDuration = 600L,
            msg = "recovered-message",
        )
        val currentMessage = CurrentMessage(
            startUptime = 200L,
            elapsed = 300L,
            msg = "running-message",
            messageId = 42L,
        )
        val initialThread = ThreadSnapshot(tid = 1, name = "initial", javaState = "RUNNABLE")
        val sampledThread = ThreadSnapshot(tid = 1, name = "sampled", javaState = "RUNNABLE")
        val initial = AnrSnapshot(
            reason = SnapshotReason.BLOCK_SUSPECT,
            captureUptime = 500L,
            captureWallTime = 1_000L,
            currentMessage = currentMessage,
            messages = listOf(frozenMessage),
        )

        val merged = BlockSnapshotMerger.merge(
            snapshot = initial,
            samples = BlockStackBuffer().apply { add(initialThread); add(sampledThread) },
            recoveredMessages = listOf(recoveredMessage),
        )

        assertEquals(listOf(recoveredMessage), merged.messages)
        assertEquals(currentMessage.copy(elapsed = 600L), merged.currentMessage)
        assertEquals(currentMessage, initial.currentMessage)
        assertEquals(listOf(initialThread, sampledThread), merged.resolveThreads())
        assertEquals(listOf(frozenMessage), initial.messages)
        assertTrue(initial.stackTable.isEmpty())
    }

    @Test
    fun `without recovered messages keeps frozen timeline`() {
        val frozenMessage = MessageEvent(
            seq = 1L,
            type = MessageEventType.WINDOW,
            startUptime = 100L,
        )
        val initial = AnrSnapshot(
            reason = SnapshotReason.BLOCK_SUSPECT,
            captureUptime = 500L,
            captureWallTime = 1_000L,
            messages = listOf(frozenMessage),
        )

        val merged = BlockSnapshotMerger.merge(
            snapshot = initial,
            samples = BlockStackBuffer(),
        )

        assertEquals(listOf(frozenMessage), merged.messages)
    }

    @Test
    fun `supplemental samples preserve first capture until the final merge using dispatch duration`() {
        val initial = runningSnapshot()
        val samples = BlockStackBuffer().apply { add(sample(42L, 1_301L)) }
        val state = StuckDetector.SuspectState("test", 42L, initial, samples)
        for (time in listOf(1_650L, 2_000L, 2_800L)) {
            state.addSupplementalSample(sample(42L, time), time, time)
        }
        assertEquals(301L, state.snapshot.currentMessage?.elapsed)

        val completed = MessageEvent(1L, MessageEventType.SLOW, 1_000L, messageId = 42L, wallDuration = 2_000L)
        val merged = state.finish(listOf(completed))
        assertEquals(initial.currentMessage?.copy(elapsed = 2_000L), merged.currentMessage)
        assertEquals(1_301L, merged.captureUptime)
        assertEquals(10_301L, merged.captureWallTime)
        assertEquals(listOf(1_301L, 1_650L, 2_000L, 2_800L), merged.samples.map { it.captureUptime })
        assertEquals(301L, initial.currentMessage?.elapsed)
    }

    @Test
    fun `unknown message and stale samples cannot overwrite first capture duration at finish`() {
        val initial = runningSnapshot()
        val state = StuckDetector.SuspectState("test", 42L, initial, BlockStackBuffer())
        for (time in listOf(null, 999L, 1_100L)) {
            state.addSupplementalSample(sample(42L, time), 0L, 0L)
        }
        assertSame(initial.currentMessage, state.finish(null).currentMessage)
        val unknown = initial.copy(currentMessage = initial.currentMessage?.copy(messageId = 0L))
        val mismatch = StuckDetector.SuspectState("test", 42L, unknown, BlockStackBuffer())
        mismatch.addSupplementalSample(sample(42L, 9_000L), 0L, 0L)
        assertSame(unknown.currentMessage, mismatch.finish(null).currentMessage)
    }

    @Test
    fun `finish uses the estimate maintained during sampling without scanning the buffer`() {
        val initial = runningSnapshot()
        val samples = BlockStackBuffer().apply { add(sample(42L, 1_301L)) }
        val state = StuckDetector.SuspectState("test", 42L, initial, samples)
        state.addSupplementalSample(sample(42L, 2_000L), 0L, 0L)
        state.addSupplementalSample(sample(43L, 9_000L), 0L, 0L)
        state.addSupplementalSample(sample(42L, 1_500L), 0L, 0L)
        state.addSupplementalSample(sample(42L, null), 0L, 0L)
        // 直接追加的样本未参与估算，收口不应从列表中重新计算。
        samples.add(sample(42L, 8_000L))
        val merged = state.finish(null)
        assertEquals(1_000L, merged.currentMessage?.elapsed)
        assertEquals(1_301L, merged.captureUptime)
        assertEquals(3, state.supplementalSampleCount)
        assertEquals(5, merged.samples.size)
        assertEquals(301L, initial.currentMessage?.elapsed)
    }

    @Test
    fun `recovery uses actual dispatch end even after detector sees a later message`() {
        val timeline = MainThreadTimeline(AnrMonitorConfig()) { 0L }
        timeline.onDispatchStart("running", 1_000L)
        val id = timeline.currentMessageId
        val initial = runningSnapshot().copy(currentMessage = CurrentMessage(1_000L, 301L, "running", id))
        val samples = BlockStackBuffer().apply { add(sample(id, 2_800L)) }
        timeline.onDispatchEnd(3_000L)
        timeline.onDispatchStart("next", 10_000L)
        timeline.onDispatchEnd(10_500L)

        val merged = BlockSnapshotMerger.merge(initial, samples, timeline.snapshotMessages())

        assertEquals(2_000L, merged.currentMessage?.elapsed)
        assertEquals(id, merged.currentMessage?.messageId)
        assertEquals(1_000L, merged.currentMessage?.startUptime)
        assertEquals(1_301L, merged.captureUptime)
    }

    @Test
    fun `complete slow or component record is authoritative while mismatched records are ignored`() {
        val initial = runningSnapshot()
        val state = StuckDetector.SuspectState("test", 42L, initial, BlockStackBuffer())
        state.addSupplementalSample(sample(42L, 3_800L), 0L, 0L)
        val invalid = listOf(
            MessageEvent(1L, MessageEventType.SLOW, 1_000L, messageId = 43L, wallDuration = 9_000L),
            MessageEvent(2L, MessageEventType.SLOW, 1_001L, messageId = 42L, wallDuration = 9_000L),
            MessageEvent(3L, MessageEventType.WINDOW, 1_000L, messageId = 42L, wallDuration = 9_000L),
            MessageEvent(4L, MessageEventType.SLOW, 1_000L, messageId = 42L, wallDuration = -1L),
        )
        assertEquals(2_800L, state.finish(invalid).currentMessage?.elapsed)
        for (type in listOf(MessageEventType.SLOW, MessageEventType.COMPONENT)) {
            val completed = MessageEvent(5L, type, 1_000L, messageId = 42L, wallDuration = 2_000L)
            val merged = state.finish(listOf(completed) + invalid)
            assertEquals(2_000L, merged.currentMessage?.elapsed)
        }
    }

    private fun runningSnapshot() = AnrSnapshot(
        SnapshotReason.BLOCK_SUSPECT, captureUptime = 1_301L, captureWallTime = 10_301L,
        currentMessage = CurrentMessage(1_000L, 301L, "running", 42L),
    )

    private fun sample(messageId: Long, time: Long?) = ThreadSnapshot(
        tid = 1, name = "main", javaState = "RUNNABLE", boundMessageId = messageId, captureUptime = time,
    )

}

class PendingQueueCapturePolicyTest {

    @Test
    fun `confirmed ANR and queue delay snapshots capture pending queue`() {
        assertFalse(PendingQueueCapturePolicy.shouldCapture(SnapshotReason.BLOCK_SUSPECT))
        assertFalse(PendingQueueCapturePolicy.shouldCapture(SnapshotReason.SIGNAL_CANDIDATE))
        assertTrue(PendingQueueCapturePolicy.shouldCapture(SnapshotReason.ANR))
        assertTrue(PendingQueueCapturePolicy.shouldCapture(SnapshotReason.QUEUE_DELAY))
    }
}

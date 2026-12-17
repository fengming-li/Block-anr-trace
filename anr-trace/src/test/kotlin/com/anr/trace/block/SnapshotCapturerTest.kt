package com.anr.trace.block

import com.anr.trace.AnrSnapshot
import com.anr.trace.CurrentMessage
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType
import com.anr.trace.SnapshotReason
import com.anr.trace.ThreadSnapshot
import com.anr.trace.stack.BlockStackBuffer
import com.anr.trace.stack.resolveThreads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        assertEquals(currentMessage, merged.currentMessage)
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

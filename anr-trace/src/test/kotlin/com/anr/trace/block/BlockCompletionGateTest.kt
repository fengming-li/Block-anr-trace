package com.anr.trace.block

import com.anr.trace.AnrEvent
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.anr.trace.SystemAnrInfo
import com.anr.trace.anr.reportConfirmedAnr
import com.anr.trace.report.EventStorageQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockCompletionGateTest {
    @Test
    fun `confirmation first suppresses recovery and repeated confirmation of same message`() {
        val gate = BlockCompletionGate()
        assertTrue(gate.tryComplete(7, 7))
        assertFalse(gate.tryComplete(7, 7))
        assertFalse(gate.tryComplete(7, 7))
        assertTrue(gate.isCompleted(7))
        assertFalse(gate.isCompleted(8))
    }

    @Test
    fun `recovery first and late confirmation do not close next message or regress watermark`() {
        val gate = BlockCompletionGate()
        assertTrue(gate.tryComplete(7, 7))
        assertFalse(gate.tryComplete(7, 8))
        assertFalse(gate.isCompleted(8))
        assertTrue(gate.tryComplete(8, 8))
        assertFalse(gate.tryComplete(7, 7))
        assertTrue(gate.isCompleted(8))
    }

    @Test
    fun `unmatched or unknown confirmation cannot consume current blocks qualification`() {
        val gate = BlockCompletionGate()
        assertFalse(gate.tryComplete(7, 8))
        assertFalse(gate.tryComplete(0, 8))
        assertFalse(gate.tryComplete(-1, 8))
        assertFalse(gate.tryComplete(8, 0))
        assertFalse(gate.isCompleted(8))
        assertTrue(gate.tryComplete(8, 8))
        assertFalse(gate.isCompleted(0))
        assertFalse(gate.isCompleted(-1))
    }

    @Test
    fun `closed message waits but future message can align and enter suspect`() {
        val gate = BlockCompletionGate()
        gate.tryComplete(7, 7)
        val same = decide(gate, 7)
        assertEquals(StuckCheckAction.WAIT, same.action)
        assertEquals(2_300L, same.nextCheckUptime)
        val next = decide(gate, 8)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, next.action)
        val future = decide(gate, 8, target = 2_500)
        assertEquals(StuckCheckAction.ALIGN_TARGET, future.action)
        assertEquals(2_500L, future.nextCheckUptime)
    }

    @Test
    fun `duplicate anr is still consumed once without restarting closed message sampling`() {
        val gate = BlockCompletionGate()
        gate.tryComplete(7, 7)
        assertEquals(StuckCheckAction.CAPTURE_ANR, decide(gate, 7, pendingAnr = true).action)
        assertFalse(gate.tryComplete(7, 7))
        assertEquals(StuckCheckAction.WAIT, decide(gate, 7).action)
    }

    @Test
    fun `old confirmation without matching block does not prevent independent anr report`() {
        val gate = BlockCompletionGate()
        var published = 0
        var blockClosed = 0
        reportConfirmedAnr(
            event = AnrEvent("anr", "test", AnrState.ANR, ConfirmSource.SIGQUIT_NOT_RESPONDING),
            initialInfo = SystemAnrInfo(status = "AVAILABLE", captureUptime = 0, captureWallTime = 0, pid = 1),
            deadlineUptime = 20_000,
            intervalMs = 500,
            running = { true }, now = { 0 }, sleep = {},
            readInfo = { throw AssertionError("already available") },
            publish = { event, completed ->
                assertEquals(AnrState.ANR, event.state)
                assertTrue(completed)
                published++
            },
            closeBlock = { if (gate.tryComplete(7, 8)) blockClosed++ },
        )
        assertEquals(1, published)
        assertEquals(0, blockClosed)
        assertFalse(gate.isCompleted(8))
    }

    @Test
    fun `only one block is queued for either ordering while writer remains busy`() {
        for (first in listOf("confirmed", "recovered")) {
            val gate = BlockCompletionGate()
            val queue = EventStorageQueue()
            val writerStarted = CountDownLatch(1)
            val releaseWriter = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val written = ArrayList<String>()
            try {
                queue.submit {
                    writerStarted.countDown()
                    check(releaseWriter.await(5, TimeUnit.SECONDS))
                }
                assertTrue(writerStarted.await(5, TimeUnit.SECONDS))
                if (gate.tryComplete(7, 7)) assertTrue(queue.submit { written.add(first) })
                if (gate.tryComplete(7, 7)) queue.submit { written.add("duplicate") }
                assertTrue(gate.isCompleted(7))
                queue.close { finished.countDown() }
                releaseWriter.countDown()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                assertEquals(listOf(first), written)
            } finally {
                releaseWriter.countDown()
                queue.close {}
            }
        }
    }

    private fun decide(
        gate: BlockCompletionGate,
        messageId: Long,
        target: Long = 1_500,
        pendingAnr: Boolean = false,
    ) = StuckCheckPolicy.decide(
        nowUptime = 2_000, currentMessageId = messageId, currentTargetUptime = target,
        suspectMessageId = 0, suspectStackIntervalMs = 150, stuckThresholdMs = 300,
        hasPendingAnr = pendingAnr, currentMessageCompleted = gate.isCompleted(messageId),
    )
}

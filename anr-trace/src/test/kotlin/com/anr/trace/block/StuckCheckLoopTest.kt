package com.anr.trace.block

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StuckCheckLoopTest {
    @Test
    fun `capture and event emission finish before next round and completion`() {
        val order = mutableListOf<String>()
        var completed = false
        val runCheck = {
            runStuckCheck(
                isRunning = { true },
                executeAction = {
                    assertFalse(completed)
                    order += "history"
                    order += "full-dump"
                    order += "confirmed-event"
                },
                scheduleNext = {
                    assertFalse(completed)
                    order += "next-round"
                },
                onFailure = { throw AssertionError(it) },
                afterCheck = { completed = true },
            )
        }

        runCheck()

        assertEquals(listOf("history", "full-dump", "confirmed-event", "next-round"), order)
        assertTrue(completed)
    }

    @Test
    fun `capture failure still resumes checking and completes notification`() {
        val error = IllegalStateException("capture failed")
        val order = mutableListOf<String>()
        var completed = false
        val runCheck = {
            runStuckCheck(
                isRunning = { true },
                executeAction = { throw error },
                scheduleNext = { order += "next-round" },
                onFailure = {
                    assertEquals(error, it)
                    order += "failure"
                },
                afterCheck = { completed = true },
            )
        }

        runCheck()

        assertEquals(listOf("failure", "next-round"), order)
        assertTrue(completed)
    }

    @Test
    fun `stopped queued task neither captures nor restarts detection`() {
        var completed = false
        val runCheck = {
            runStuckCheck(
                isRunning = { false },
                executeAction = { throw AssertionError("must not capture") },
                scheduleNext = { throw AssertionError("must not resume") },
                onFailure = { throw AssertionError(it) },
                afterCheck = { completed = true },
            )
        }

        runCheck()

        assertTrue(completed)
    }

    @Test
    fun `stop during dump prevents starting another check chain`() {
        var running = true
        var captured = false
        var completed = false
        val runCheck = {
            runStuckCheck(
                isRunning = { running },
                executeAction = {
                    captured = true
                    running = false
                },
                scheduleNext = { throw AssertionError("must not resume after stop") },
                onFailure = { throw AssertionError(it) },
                afterCheck = { completed = true },
            )
        }

        runCheck()

        assertTrue(captured)
        assertTrue(completed)
    }

    @Test
    fun `nonrunning check completes without executing capture`() {
        var completed = false
        val runCheck = {
            runStuckCheck(
                isRunning = { false },
                executeAction = { throw AssertionError("must not capture") },
                scheduleNext = { throw AssertionError("must not resume") },
                onFailure = { throw AssertionError(it) },
                afterCheck = { completed = true },
            )
        }

        runCheck()

        assertTrue(completed)
    }

    @Test
    fun `failure while resuming cannot leave completion pending`() {
        val failures = mutableListOf<Throwable>()
        var completed = false
        val runCheck = {
            runStuckCheck(
                isRunning = { true },
                executeAction = {},
                scheduleNext = { throw IllegalStateException("resume failed") },
                onFailure = { failures += it },
                afterCheck = { completed = true },
            )
        }

        runCheck()

        assertEquals(1, failures.size)
        assertTrue(completed)
    }

    @Test
    fun `next round reads new message only after dump ends on detector executor`() {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "anr-detector-test") }
        val dumpStarted = CountDownLatch(1)
        val releaseDump = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val currentMessage = AtomicLong(7L)
        val decision = AtomicReference<StuckCheckDecision>()
        val captureThread = AtomicReference<Thread>()
        val checkThread = AtomicReference<Thread>()
        val runCheck = {
            runStuckCheck(
                isRunning = { true },
                executeAction = {
                    captureThread.set(Thread.currentThread())
                    dumpStarted.countDown()
                    check(releaseDump.await(5, TimeUnit.SECONDS))
                },
                scheduleNext = {
                    checkThread.set(Thread.currentThread())
                    decision.set(
                        StuckCheckPolicy.decide(
                            nowUptime = 2_000L,
                            currentMessageId = currentMessage.get(),
                            currentTargetUptime = 1_900L,
                            suspectMessageId = 0L,
                            suspectStackIntervalMs = 150L,
                            stuckThresholdMs = 300L,
                        ),
                    )
                },
                onFailure = { throw AssertionError(it) },
                afterCheck = { completed.countDown() },
            )
        }
        try {
            executor.execute { runCheck() }
            assertTrue(dumpStarted.await(5, TimeUnit.SECONDS))
            assertEquals(1L, completed.count)
            assertEquals(null, decision.get())
            currentMessage.set(8L)
            releaseDump.countDown()
            assertTrue(completed.await(5, TimeUnit.SECONDS))

            assertEquals(StuckCheckAction.ENTER_SUSPECT, decision.get().action)
            assertEquals(captureThread.get(), checkThread.get())
            assertEquals("anr-detector-test", checkThread.get().name)
        } finally {
            releaseDump.countDown()
            executor.shutdownNow()
        }
    }
}

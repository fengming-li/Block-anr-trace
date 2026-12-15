package com.anr.trace.utils

import com.anr.trace.block.runStuckCheck
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class InFlightSlotTest {
    @Test fun `active candidate rejects duplicate signal`() {
        val slot = InFlightSlot<Any>(); val token = Any()
        assertTrue(slot.trySet(token)); assertFalse(slot.trySet(Any()))
        assertSame(token, slot.current)
    }
    @Test fun `submission returns while request remains held`() {
        val slot = InFlightSlot<Any>(); val request = Any()
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(executor.submit<Boolean> { slot.trySet(request) }.get(2, TimeUnit.SECONDS))
            assertSame(request, slot.current); assertFalse(slot.trySet(Any()))
        } finally { executor.shutdownNow() }
    }
    @Test fun `completed request allows next request`() {
        val slot = InFlightSlot<Any>(); val first = Any(); val next = Any()
        slot.trySet(first); assertTrue(slot.clear(first)); assertTrue(slot.trySet(next))
    }
    @Test fun `old finally cannot clear a new candidate`() {
        val slot = InFlightSlot<Any>(); val first = Any(); val next = Any()
        slot.trySet(first); slot.clear(first); slot.trySet(next)
        assertFalse(slot.clear(first)); assertSame(next, slot.current)
    }
    @Test fun `failed submission releases only its request`() {
        val slot = InFlightSlot<Any>(); val request = Any()
        slot.trySet(request)
        try { throw IllegalStateException("rejected") } catch (_: IllegalStateException) { slot.clear(request) }
        assertNull(slot.current); assertTrue(slot.trySet(Any()))
    }
    @Test fun `duplicate completion cannot clear next owner`() {
        val slot = InFlightSlot<Any>(); val first = Any(); val next = Any()
        slot.trySet(first); slot.clear(first); slot.trySet(next)
        slot.clear(first); slot.clear(first)
        assertSame(next, slot.current)
    }
    @Test fun `stop clears request and stale release is harmless`() {
        val slot = InFlightSlot<Any>(); val first = Any(); val next = Any()
        slot.trySet(first); slot.clear(); assertNull(slot.current)
        slot.trySet(next); slot.clear(first); assertSame(next, slot.current)
    }
    @Test fun `rejected detector submission can release immediately`() {
        val slot = InFlightSlot<Any>(); val request = Any()
        slot.trySet(request); slot.clear(request)
        assertTrue(slot.trySet(Any()))
    }
    @Test fun `stopped check clears request without executing action`() {
        val slot = InFlightSlot<Any>(); val request = Any(); slot.trySet(request)
        runStuckCheck({ false }, { fail("must not capture") }, { fail("must not schedule") },
            { throw AssertionError(it) }, { slot.clear(request) })
        assertNull(slot.current)
    }
    @Test fun `capture failure releases request after scheduling next round`() {
        val slot = InFlightSlot<Any>(); val request = Any(); slot.trySet(request)
        var resumed = false
        runStuckCheck({ true }, { throw IllegalStateException("capture failed") },
            { assertSame(request, slot.current); resumed = true }, {}, { slot.clear(request) })
        assertTrue(resumed); assertNull(slot.current)
    }
    @Test fun `concurrent signals acquire only one slot`() {
        val slot = InFlightSlot<Any>(); val executor = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val attempts = List(20) { executor.submit<Boolean> {
                check(start.await(5, TimeUnit.SECONDS)); slot.trySet(Any())
            } }
            start.countDown()
            assertEquals(1, attempts.count { it.get(5, TimeUnit.SECONDS) })
        } finally { start.countDown(); executor.shutdownNow() }
    }
}

package com.anr.trace.block

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueProbeCycleTest {
    @Test
    fun `consecutive missed probes report once until the main queue handles a probe`() {
        val cycle = QueueProbeCycle(thresholdMs = 5_000)
        assertNull(cycle.observe(1_000))
        val first = cycle.next(1_000)
        assertNull(cycle.observe(5_999))
        val evidence = requireNotNull(cycle.observe(6_000))
        assertEquals(1_000L, evidence.scheduledUptime)
        assertEquals(6_000L, evidence.observedUptime)
        assertEquals(5_000L, evidence.thresholdMs)
        cycle.next(6_000)
        first.run()
        assertNull(cycle.observe(11_000))
        cycle.next(11_000)
        assertNull(cycle.observe(16_000))

        cycle.next(16_000).run()
        assertNull(cycle.observe(21_000))
        cycle.next(21_000)
        assertEquals(21_000L, requireNotNull(cycle.observe(26_000)).scheduledUptime)
    }

    @Test
    fun `late detector measures only a probe still waiting on main`() {
        val cycle = QueueProbeCycle(thresholdMs = 5_000)
        cycle.next(2_000).run()
        assertNull(cycle.observe(12_000))
        cycle.next(12_000)
        val evidence = requireNotNull(cycle.observe(19_000))
        assertEquals(7_000L, evidence.observedUptime - evidence.scheduledUptime)
        assertNull(cycle.observe(20_000))
    }
}

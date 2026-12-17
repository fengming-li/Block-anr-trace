package com.anr.trace.block

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PendingQueueProbeTest {
    @Test
    fun `a stalled main queue reports once at the deadline`() {
        val probe = PendingQueueProbe(scheduled = 2_000, thresholdMs = 5_000)
        assertNull(probe.observe(6_999))
        val evidence = requireNotNull(probe.observe(7_000))
        assertEquals(5_000L, evidence.delayMs)
        assertNull(probe.observe(10_000))
        probe.acknowledge()
        assertNull(probe.observe(12_001))
    }

    @Test
    fun `acknowledged probe never reports even if the timeout callback runs late`() {
        val probe = PendingQueueProbe(2_000, 5_000)
        probe.acknowledge()
        assertNull(probe.observe(12_000))
    }
}

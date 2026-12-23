package com.anr.trace.block

import com.anr.trace.DetectorScheduling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectorSchedulingBaselineTest {
    private val logs = mutableListOf<String>()
    private var reads = 0
    private var mainReads = 0
    private var mainRaw: String? = null
    private var observedAt = 0L
    private var raw: String? = "100 10 1"
    private val baseline = DetectorSchedulingBaseline(
        readDetector = { reads++; ProcStatReader.parseScheduling(raw) },
        readMain = { mainReads++; ProcStatReader.parseScheduling(mainRaw) },
        uptimeMillis = { observedAt },
        log = { logs.add(it) },
    )

    private fun check(dueAt: Long, enteredAt: Long, readAt: Long = enteredAt): DetectorScheduling? {
        observedAt = readAt
        return baseline.observe(postedAt = dueAt - 1, dueAt = dueAt, enteredAt = enteredAt)
    }

    @Test fun `ordinary checks read at startup and at most once in thirty seconds`() {
        assertNull(check(100, 100))
        assertNull(check(200, 5_199))
        assertNull(check(30_099, 30_099))
        assertEquals(1, reads)
        raw = "120 30 2"
        assertNull(check(30_100, 30_100))
        assertEquals(2, reads)

        raw = "200 130 4"
        assertEquals(DetectorScheduling(30_199, 30_200, 35_200, 30_100, 35_207, 80, 100),
            check(30_200, 35_200, readAt = 35_207))
        assertEquals(3, reads)
        assertEquals(3, mainReads)
        assertEquals(3, logs.size)
        assertTrue(logs[0].contains("reason=initial"))
        assertTrue(logs[1].contains("reason=periodic"))
        assertTrue(logs[1].contains("intervalMs=30000"))
        assertTrue(logs[2].contains("reason=late lateMs=5000"))
        assertTrue(logs[2].contains("intervalMs=5107"))
        assertTrue(logs[2].contains("detectorDeltaWaitNs=100"))
    }

    @Test fun `late check measures against previous baseline even when baseline refresh is overdue`() {
        check(100, 100)
        raw = "200 7000000010 12"
        assertEquals(DetectorScheduling(399, 400, 96_400, 100, 96_400, 100, 7_000_000_000L),
            check(400, 96_400))
        raw = "200 7000000020 13"
        assertEquals(DetectorScheduling(96_999, 97_000, 102_000, 96_400, 102_000, 0, 10),
            check(97_000, 102_000))
    }

    @Test fun `late checks compare both threads independently even after a recent refresh`() {
        raw = null
        mainRaw = "20 50 1"
        val first = requireNotNull(check(100, 5_100))
        assertNull(first.mainThreadDeltaSchedRunningNs)
        assertNull(first.mainThreadDeltaSchedRunnableWaitNs)

        raw = "400 10 2"
        mainRaw = "25 130 3"
        val mainOnly = requireNotNull(check(5_101, 10_101))
        assertEquals(5_100L, mainOnly.baselineUptime)
        assertNull(mainOnly.deltaSchedRunningNs)
        assertEquals(5L, mainOnly.mainThreadDeltaSchedRunningNs)
        assertEquals(80L, mainOnly.mainThreadDeltaSchedRunnableWaitNs)

        raw = "450 200 4"
        mainRaw = "26 100 4"
        val detectorOnly = requireNotNull(check(10_102, 15_102))
        assertEquals(50L, detectorOnly.deltaSchedRunningNs)
        assertEquals(190L, detectorOnly.deltaSchedRunnableWaitNs)
        assertNull(detectorOnly.mainThreadDeltaSchedRunningNs)
        assertNull(detectorOnly.mainThreadDeltaSchedRunnableWaitNs)
    }

    @Test fun `missing counter and reset preserve timing without fabricating zero deltas`() {
        val first = requireNotNull(check(100, 5_100))
        assertNull(first.baselineUptime)
        assertNull(first.deltaSchedRunningNs)
        raw = "120 missing 3"
        assertNull(requireNotNull(check(5_101, 10_101)).deltaSchedRunnableWaitNs)
        raw = "150 50 4"
        assertNull(requireNotNull(check(10_102, 15_102)).baselineUptime)
        raw = "140 60 6"
        assertNull(requireNotNull(check(15_103, 20_103)).deltaSchedRunningNs)
        raw = "140 60 7"
        assertEquals(0L, requireNotNull(check(20_104, 25_104)).deltaSchedRunnableWaitNs)
    }
}

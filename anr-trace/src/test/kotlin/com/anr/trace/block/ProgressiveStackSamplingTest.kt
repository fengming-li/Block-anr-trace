package com.anr.trace.block

import com.anr.trace.AnrMonitorConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressiveStackSamplingTest {
    private val config = AnrMonitorConfig()

    @Test
    fun `first three supplemental gaps are fast next thirteen ramp then stay at 800 ms`() {
        val expected = listOf(
            150L, 150L, 150L,
            177L, 204L, 231L, 258L, 285L, 312L, 338L,
            365L, 392L, 419L, 446L, 473L, 500L,
            800L, 800L,
        )
        assertEquals(expected, expected.indices.map { ProgressiveStackSampling.nextIntervalMs(it, config) })
    }

    @Test
    fun `default schedule switches near five seconds then samples every 800 ms`() {
        var time = config.stuckThresholdMs
        val sampleTimes = arrayListOf(time)
        repeat(config.maxSuspectStackSamples) { completed ->
            time += ProgressiveStackSampling.nextIntervalMs(completed, config)
            sampleTimes.add(time)
        }
        assertEquals(listOf(300L, 450L, 600L, 750L), sampleTimes.take(4))
        assertEquals(927L, sampleTimes[4])
        assertEquals(4_650L, sampleTimes[15])
        assertEquals(5_150L, sampleTimes[16])
        assertEquals(5_950L, sampleTimes[17])
        assertEquals(16_350L, sampleTimes.last())
        assertEquals(30, config.maxSuspectStackSamples)
    }

    @Test
    fun `disabled progression uses configured fixed interval throughout`() {
        val fixed = config.copy(progressiveStackSamplingEnabled = false, suspectStackIntervalMs = 230)
        assertTrue(listOf(0, 2, 3, 15, 16, 30, Int.MAX_VALUE).all {
            ProgressiveStackSampling.nextIntervalMs(it, fixed) == 230L
        })
    }

    @Test
    fun `custom base is respected and long intervals never shrink`() {
        val custom = config.copy(suspectStackIntervalMs = 300)
        assertEquals(300L, ProgressiveStackSampling.nextIntervalMs(2, custom))
        assertEquals(315L, ProgressiveStackSampling.nextIntervalMs(3, custom))
        assertEquals(500L, ProgressiveStackSampling.nextIntervalMs(15, custom))
        assertEquals(800L, ProgressiveStackSampling.nextIntervalMs(16, custom))
        val long = config.copy(suspectStackIntervalMs = 2_000)
        assertTrue((0..30).all { ProgressiveStackSampling.nextIntervalMs(it, long) == 2_000L })
    }

    @Test
    fun `invalid count and interval are normalized without zero delay or overflow in ramp`() {
        assertEquals(1L, ProgressiveStackSampling.nextIntervalMs(-1, config.copy(suspectStackIntervalMs = 0)))
        assertEquals(500L, ProgressiveStackSampling.nextIntervalMs(15, config.copy(suspectStackIntervalMs = -10)))
        assertEquals(Long.MAX_VALUE, ProgressiveStackSampling.nextIntervalMs(15,
            config.copy(suspectStackIntervalMs = Long.MAX_VALUE)))
        assertEquals(800L, ProgressiveStackSampling.nextIntervalMs(Int.MAX_VALUE, config))
    }

    @Test
    fun `message change closes old block immediately and new suspect restarts fast phase`() {
        val lateInterval = ProgressiveStackSampling.nextIntervalMs(20, config)
        val old = StuckCheckPolicy.decide(5_000, 2, 4_800, 1, lateInterval, config.stuckThresholdMs)
        assertEquals(StuckCheckAction.FINISH_BLOCK, old.action)
        assertEquals(5_000L, old.nextCheckUptime)
        val newInterval = ProgressiveStackSampling.nextIntervalMs(0, config)
        val next = StuckCheckPolicy.decide(old.nextCheckUptime, 2, 4_800, 0, newInterval, config.stuckThresholdMs)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, next.action)
        assertEquals(5_150L, next.nextCheckUptime)
    }

    @Test
    fun `late sampling cannot delay anr priority target alignment or idle checks`() {
        val interval = ProgressiveStackSampling.nextIntervalMs(20, config)
        val anr = StuckCheckPolicy.decide(5_000, 1, 300, 1, interval, 300, hasPendingAnr = true)
        assertEquals(StuckCheckAction.CAPTURE_ANR, anr.action)
        assertEquals(5_000L, anr.nextCheckUptime)
        val target = StuckCheckPolicy.decide(5_000, 2, 5_200, 0, interval, 300)
        assertEquals(StuckCheckAction.ALIGN_TARGET, target.action)
        assertEquals(5_200L, target.nextCheckUptime)
        val idle = StuckCheckPolicy.decide(5_000, 0, 0, 0, interval, 300)
        assertEquals(StuckCheckAction.WAIT, idle.action)
        assertEquals(5_300L, idle.nextCheckUptime)
    }

    @Test
    fun `reaching sample budget keeps a finite next recovery check`() {
        val interval = ProgressiveStackSampling.nextIntervalMs(config.maxSuspectStackSamples, config)
        val waiting = StuckCheckPolicy.decide(20_000, 1, 300, 1, interval, 300)
        assertEquals(20_800L, waiting.nextCheckUptime)
        val recovered = StuckCheckPolicy.decide(waiting.nextCheckUptime, 0, 0, 1, interval, 300)
        assertEquals(StuckCheckAction.FINISH_BLOCK, recovered.action)
        assertEquals(waiting.nextCheckUptime, recovered.nextCheckUptime)
    }
}

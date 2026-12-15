package com.anr.trace.block

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StuckCheckPolicyTest {

    @Test
    fun `pending ANR overrides idle with no current message`() {
        val decision = decide(1_000L, 0L, 0L, hasPendingAnr = true)
        assertEquals(StuckCheckAction.CAPTURE_ANR, decision.action)
        assertEquals(1_000L, decision.nextCheckUptime)
    }

    @Test
    fun `pending ANR overrides recovery when messages switch`() {
        val decision = decide(1_000L, 8L, 1_300L, suspectMessageId = 7L, hasPendingAnr = true)
        assertEquals(StuckCheckAction.CAPTURE_ANR, decision.action)
    }

    @Test
    fun `pending ANR overrides suspect recovery when target is cleared`() {
        val decision = decide(1_000L, 7L, 0L, suspectMessageId = 7L, hasPendingAnr = true)
        assertEquals(StuckCheckAction.CAPTURE_ANR, decision.action)
    }

    @Test
    fun `pending ANR overrides future target alignment`() {
        val decision = decide(1_000L, 7L, 1_300L, hasPendingAnr = true)
        assertEquals(StuckCheckAction.CAPTURE_ANR, decision.action)
    }

    @Test
    fun `pending ANR overrides periodic suspect sampling`() {
        val decision = decide(1_300L, 7L, 1_000L, suspectMessageId = 7L, hasPendingAnr = true)
        assertEquals(StuckCheckAction.CAPTURE_ANR, decision.action)
    }

    @Test
    fun `consumed ANR request resumes idle instead of dumping again`() {
        val confirmed = decide(1_000L, 0L, 0L, hasPendingAnr = true)
        val next = decide(confirmed.nextCheckUptime, 0L, 0L)
        assertEquals(StuckCheckAction.WAIT, next.action)
        assertEquals(1_500L, next.nextCheckUptime)
    }

    @Test
    fun `callback before target realigns by time`() {
        val decision = decide(
            nowUptime = 1_200L,
            currentMessageId = 7L,
            currentTargetUptime = 1_300L,
        )

        assertEquals(StuckCheckAction.ALIGN_TARGET, decision.action)
        assertEquals(1_300L, decision.nextCheckUptime)
    }

    @Test
    fun `suspect callback before target also realigns by time`() {
        val decision = decide(
            nowUptime = 1_200L,
            currentMessageId = 7L,
            currentTargetUptime = 1_300L,
            suspectMessageId = 7L,
        )

        assertEquals(StuckCheckAction.ALIGN_TARGET, decision.action)
        assertEquals(1_300L, decision.nextCheckUptime)
    }

    @Test
    fun `message already past target enters suspect directly`() {
        val decision = decide(
            nowUptime = 1_700L,
            currentMessageId = 8L,
            currentTargetUptime = 1_600L,
        )

        assertEquals(StuckCheckAction.ENTER_SUSPECT, decision.action)
        assertEquals(2_200L, decision.nextCheckUptime)
    }

    @Test
    fun `message enters suspect exactly at target`() {
        val decision = decide(
            nowUptime = 1_300L,
            currentMessageId = 7L,
            currentTargetUptime = 1_300L,
        )

        assertEquals(StuckCheckAction.ENTER_SUSPECT, decision.action)
        assertEquals(1_800L, decision.nextCheckUptime)
    }

    @Test
    fun `same suspect message samples again after target`() {
        val decision = decide(
            nowUptime = 1_800L,
            currentMessageId = 7L,
            currentTargetUptime = 1_300L,
            suspectMessageId = 7L,
        )

        assertEquals(StuckCheckAction.SAMPLE_SUSPECT, decision.action)
        assertEquals(2_300L, decision.nextCheckUptime)
    }

    @Test
    fun `suspect finishes when current message changes`() {
        val decision = decide(
            nowUptime = 1_800L,
            currentMessageId = 8L,
            currentTargetUptime = 2_000L,
            suspectMessageId = 7L,
        )

        assertEquals(StuckCheckAction.FINISH_BLOCK, decision.action)
        assertEquals(1_800L, decision.nextCheckUptime)
    }

    @Test
    fun `suspect finishes when message becomes idle`() {
        val decision = decide(
            nowUptime = 1_800L,
            currentMessageId = 0L,
            currentTargetUptime = 0L,
            suspectMessageId = 7L,
        )

        assertEquals(StuckCheckAction.FINISH_BLOCK, decision.action)
        assertEquals(1_800L, decision.nextCheckUptime)
    }

    @Test
    fun `idle without suspect keeps monitoring`() {
        val decision = decide(
            nowUptime = 1_800L,
            currentMessageId = 0L,
            currentTargetUptime = 0L,
        )

        assertEquals(StuckCheckAction.WAIT, decision.action)
        assertEquals(2_300L, decision.nextCheckUptime)
    }

    @Test
    fun `old timeout aligns to latest message then captures at 500ms threshold`() {
        // A、B 已结束，C 在 1300 开始；旧任务仍在 1500 醒来，不需要任何消息通知。
        val aligned = decide(1_500L, currentMessageId = 3L, currentTargetUptime = 1_800L)
        assertEquals(StuckCheckAction.ALIGN_TARGET, aligned.action)
        assertEquals(1_800L, aligned.nextCheckUptime)

        val reached = decide(aligned.nextCheckUptime, 3L, 1_800L)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, reached.action)
        assertEquals(2_300L, reached.nextCheckUptime)

        val sampled = decide(reached.nextCheckUptime, 3L, 1_800L, suspectMessageId = 3L)
        assertEquals(StuckCheckAction.SAMPLE_SUSPECT, sampled.action)
    }

    @Test
    fun `message after idle is detected without a start notification`() {
        val idle = decide(1_000L, 0L, 0L)
        assertEquals(1_500L, idle.nextCheckUptime)
        // 新消息在 1100 开始，目标 1600；空闲检查先发现，再对齐到阈值。
        val aligned = decide(idle.nextCheckUptime, 1L, 1_600L)
        assertEquals(1_600L, aligned.nextCheckUptime)
        assertEquals(StuckCheckAction.ALIGN_TARGET, aligned.action)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, decide(aligned.nextCheckUptime, 1L, 1_600L).action)
    }

    @Test
    fun `recovered block continues monitoring idle and subsequent messages`() {
        val recovered = decide(2_000L, 0L, 0L, suspectMessageId = 7L)
        assertEquals(StuckCheckAction.FINISH_BLOCK, recovered.action)
        val idle = decide(recovered.nextCheckUptime, 0L, 0L)
        assertEquals(2_500L, idle.nextCheckUptime)
        val next = decide(idle.nextCheckUptime, 8L, 2_400L)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, next.action)
    }

    @Test
    fun `switch to already overdue message closes previous block then captures new one`() {
        val recovered = decide(2_500L, 8L, 2_400L, suspectMessageId = 7L)
        assertEquals(StuckCheckAction.FINISH_BLOCK, recovered.action)
        assertEquals(2_500L, recovered.nextCheckUptime)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, decide(recovered.nextCheckUptime, 8L, 2_400L).action)
    }

    @Test
    fun `confirmed block waits for original message recovery and keeps monitoring next message`() {
        val confirmed = decide(2_000L, 7L, 1_500L, hasPendingAnr = true)
        assertEquals(StuckCheckAction.CAPTURE_ANR, confirmed.action)
        assertEquals(2_000L, confirmed.nextCheckUptime)
        val stillBlocked = decide(confirmed.nextCheckUptime, 7L, 1_500L, currentMessageCompleted = true)
        assertEquals(StuckCheckAction.WAIT, stillBlocked.action)
        assertEquals(2_500L, stillBlocked.nextCheckUptime)
        val next = decide(3_000L, 8L, 2_800L)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, next.action)
    }

    @Test
    fun `invalid nonpositive intervals cannot create busy polling`() {
        val idle = StuckCheckPolicy.decide(1_000L, 0L, 0L, 0L, 0L, 0L)
        assertEquals(1_001L, idle.nextCheckUptime)
        val suspect = StuckCheckPolicy.decide(1_000L, 1L, 500L, 1L, -1L, 500L)
        assertEquals(1_001L, suspect.nextCheckUptime)
    }

    @Test
    fun `entering suspect uses configured 300ms sample interval`() {
        val decision = decide(1_300L, 7L, 1_300L, stuckThresholdMs = 300L, suspectStackIntervalMs = 300L)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, decision.action)
        assertEquals(1_600L, decision.nextCheckUptime)
    }

    @Test
    fun `sampling suspect uses configured 300ms sample interval`() {
        val decision = decide(1_600L, 7L, 1_300L, 7L, stuckThresholdMs = 300L, suspectStackIntervalMs = 300L)
        assertEquals(StuckCheckAction.SAMPLE_SUSPECT, decision.action)
        assertEquals(1_900L, decision.nextCheckUptime)
    }

    @Test
    fun `sample interval is respected independently of threshold`() {
        listOf(100L, 500L).forEach { interval ->
            val decision = decide(1_300L, 7L, 1_300L, stuckThresholdMs = 300L, suspectStackIntervalMs = interval)
            assertEquals(StuckCheckAction.ENTER_SUSPECT, decision.action)
            assertEquals(1_300L + interval, decision.nextCheckUptime)
            val sampled = decide(decision.nextCheckUptime, 7L, 1_300L, 7L, stuckThresholdMs = 300L, suspectStackIntervalMs = interval)
            assertEquals(StuckCheckAction.SAMPLE_SUSPECT, sampled.action)
            assertEquals(decision.nextCheckUptime + interval, sampled.nextCheckUptime)
        }
    }

    @Test
    fun `next message can be captured before ending inside former 500ms gap`() {
        val first = decide(1_300L, 7L, 1_300L, stuckThresholdMs = 300L, suspectStackIntervalMs = 300L)
        // A 在 1310 结束，B 在 1320 开始、1670 结束；旧的 1800 检查会错过整个 B。
        assertEquals(1_600L, first.nextCheckUptime)
        val recovered = decide(first.nextCheckUptime, 8L, 1_620L, 7L, stuckThresholdMs = 300L, suspectStackIntervalMs = 300L)
        assertEquals(StuckCheckAction.FINISH_BLOCK, recovered.action)
        val aligned = decide(recovered.nextCheckUptime, 8L, 1_620L, stuckThresholdMs = 300L, suspectStackIntervalMs = 300L)
        assertEquals(StuckCheckAction.ALIGN_TARGET, aligned.action)
        assertEquals(1_620L, aligned.nextCheckUptime)
        val next = decide(aligned.nextCheckUptime, 8L, 1_620L, stuckThresholdMs = 300L, suspectStackIntervalMs = 300L)
        assertEquals(StuckCheckAction.ENTER_SUSPECT, next.action)
        assertTrue(aligned.nextCheckUptime < 1_670L)
    }

    private fun decide(
        nowUptime: Long,
        currentMessageId: Long,
        currentTargetUptime: Long,
        suspectMessageId: Long = 0L,
        hasPendingAnr: Boolean = false,
        stuckThresholdMs: Long = 500L,
        suspectStackIntervalMs: Long = 500L,
        currentMessageCompleted: Boolean = false,
    ): StuckCheckDecision = StuckCheckPolicy.decide(
        nowUptime = nowUptime,
        currentMessageId = currentMessageId,
        currentTargetUptime = currentTargetUptime,
        suspectMessageId = suspectMessageId,
        suspectStackIntervalMs = suspectStackIntervalMs,
        stuckThresholdMs = stuckThresholdMs,
        hasPendingAnr = hasPendingAnr,
        currentMessageCompleted = currentMessageCompleted,
    )
}

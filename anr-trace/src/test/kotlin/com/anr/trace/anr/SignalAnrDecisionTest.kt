package com.anr.trace.anr

import com.anr.trace.ConfirmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** SIGQUIT 必须与第二项证据组合，禁止单证据确认。 */
class SignalAnrDecisionTest {

    @Test
    fun `signal only has no confirmed source`() {
        assertNull(SignalAnrDecision.confirmSource(queueBlocked = false, notResponding = false))
    }

    @Test
    fun `queue blocked confirms signal candidate`() {
        assertEquals(
            ConfirmSource.SIGQUIT_QUEUE_BLOCKED,
            SignalAnrDecision.confirmSource(queueBlocked = true, notResponding = false),
        )
    }

    @Test
    fun `not responding confirms signal candidate`() {
        assertEquals(
            ConfirmSource.SIGQUIT_NOT_RESPONDING,
            SignalAnrDecision.confirmSource(queueBlocked = false, notResponding = true),
        )
    }

    @Test
    fun `both evidences use strongest source`() {
        assertEquals(
            ConfirmSource.SIGQUIT_QUEUE_BLOCKED_AND_NOT_RESPONDING,
            SignalAnrDecision.confirmSource(queueBlocked = true, notResponding = true),
        )
    }
}

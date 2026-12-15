package com.anr.trace

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 配置阈值测试。 */
class AnrMonitorConfigTest {

    @Test
    fun `stuck threshold is a single positive value`() {
        val config = AnrMonitorConfig()

        // 卡顿检测不再区分前后台，使用单一阈值；此处校验其为正值
        assertTrue(config.stuckThresholdMs > 0L)
    }

    @Test
    fun `default thresholds are ordered`() {
        val config = AnrMonitorConfig()

        // 慢消息阈值必须不高于卡顿阈值，否则时间线里不会留下卡顿前的慢消息记录
        assertTrue(config.slowMessageThresholdMs <= config.stuckThresholdMs)
        assertTrue(config.signalConfirmTimeoutMs > config.confirmIntervalMs)
        // 后台 queueBlocked 阈值应不短于前台，降低后台任务误判。
        assertTrue(
            config.backgroundQueueBlockedThresholdMs >= config.foregroundQueueBlockedThresholdMs,
        )
    }
}

class EventPersistencePolicyTest {

    private val block = AnrEvent(
        eventId = "block",
        processName = "test",
        state = AnrState.BLOCK,
        confirmSource = ConfirmSource.NONE,
    )

    @Test
    fun `ordinary block uses delayed batch storage`() {
        assertFalse(EventPersistencePolicy.shouldSaveImmediately(block, applyBlockSampling = true))
    }

    @Test
    fun `signal confirmed block saves immediately`() {
        assertTrue(EventPersistencePolicy.shouldSaveImmediately(block, applyBlockSampling = false))
    }

    @Test
    fun `confirmed event always saves immediately`() {
        val confirmed = block.copy(
            state = AnrState.ANR,
            confirmSource = ConfirmSource.EXIT_INFO,
        )

        assertTrue(EventPersistencePolicy.shouldSaveImmediately(confirmed, applyBlockSampling = true))
    }
}

class BlockEventSamplingTest {

    private val block = AnrEvent(
        eventId = "block",
        processName = "test",
        state = AnrState.BLOCK,
        confirmSource = ConfirmSource.NONE,
    )

    @Test
    fun `confirmed anr block bypasses ordinary block sampling`() {
        var sampled = false
        // 确认收口的 BLOCK 携带实际来源，仍必须绕过普通卡顿采样。
        val confirmedBlock = block.copy(confirmSource = ConfirmSource.SIGQUIT_QUEUE_BLOCKED)

        assertFalse(
            BlockEventSampling.shouldDrop(
                event = confirmedBlock,
                applyBlockSampling = false,
                blockSampleRate = 0.1f,
                sampleProvider = {
                    sampled = true
                    1f
                },
            ),
        )
        assertFalse(sampled)
    }

    @Test
    fun `ordinary block still follows configured sampling rate`() {
        assertTrue(
            BlockEventSampling.shouldDrop(
                event = block,
                applyBlockSampling = true,
                blockSampleRate = 0.1f,
                sampleProvider = { 0.9f },
            ),
        )
    }
}

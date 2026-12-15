package com.anr.trace.block

import com.anr.trace.AnrMonitorConfig

/** 首采不计补抓次数；同一个检查时间同时承担抓栈和恢复检查，不维护第二条时间线。 */
// read-采样间隔策略
internal object ProgressiveStackSampling {
    // 首抓后只密集补抓 3 次，尽早拉长间隔，减少持续卡顿期间的抓栈开销。
    private const val FAST_SAMPLES = 3
    // 默认首抓和前三次补抓共 750ms，再用 13 次递增间隔覆盖 4400ms，约 5s 后进入固定间隔。
    private const val RAMP_SAMPLES = 13
    private const val RAMP_INTERVAL_MS = 500L
    // 后期补抓与恢复检查共用间隔，缩短长卡顿结束后的检测等待时间。
    private const val LATE_INTERVAL_MS = 800L

    fun nextIntervalMs(completedSupplementalSamples: Int, config: AnrMonitorConfig): Long {
        val base = config.suspectStackIntervalMs.coerceAtLeast(1L)
        if (!config.progressiveStackSamplingEnabled) return base
        val count = completedSupplementalSamples.coerceAtLeast(0)
        if (count < FAST_SAMPLES) return base
        if (count >= FAST_SAMPLES + RAMP_SAMPLES) return maxOf(base, LATE_INTERVAL_MS)
        // 每步独立四舍五入到毫秒，避免整除持续向下截断。自定义基础间隔较大时不反向缩短。
        val step = count - FAST_SAMPLES + 1
        val increase = (maxOf(base, RAMP_INTERVAL_MS) - base) * step
        return base + (increase + RAMP_SAMPLES / 2) / RAMP_SAMPLES
    }
}

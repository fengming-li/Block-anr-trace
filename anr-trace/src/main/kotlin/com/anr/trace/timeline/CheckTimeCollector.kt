package com.anr.trace.timeline

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.CheckTimeSample

/**
 * 线程调度偏差采集（CheckTime）。
 *
 * 原理：独立子线程按固定节拍自我调度，每次醒来用实际间隔减去期望间隔得到偏差。
 * 偏差持续偏大说明线程拿不到 CPU，即系统负载高或调度受抑制——据此可以区分
 * 「机器卡」与「我们的代码卡」。
 *
 * 本采集器测量的是「线程能否被及时调度」，
 * 如果同一线程还承担卡死检测或快照采集这类重活，自身耗时就会污染测量结果。
 * 因此这里只做时间测量，绝不做任何耗时操作。
 */
internal class CheckTimeCollector(private val config: AnrMonitorConfig) {

    private val samples = RingBuffer<CheckTimeSample>(config.checkTimeCapacity)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    /** 上一次节拍的时刻，仅本线程访问。 */
    private var lastTickUptime: Long = 0L

    /** 最近一次观测到的偏差，供判定与快照读取。 */
    @Volatile
    var lastDelta: Long = 0L
        private set

    private val tickRunnable = Runnable { onTick() }

    fun start() {
        if (!config.checkTimeEnabled || thread != null) return
        val handlerThread = HandlerThread("anr-check-time").apply { start() }
        thread = handlerThread
        handler = Handler(handlerThread.looper).also {
            lastTickUptime = SystemClock.uptimeMillis()
            it.postDelayed(tickRunnable, config.checkTimeIntervalMs)
        }
    }

    private fun onTick() {
        val now = SystemClock.uptimeMillis()
        val expected = config.checkTimeIntervalMs
        val last = lastTickUptime
        if (last > 0L) {
            val actual = now - last
            val delta = actual - expected
            lastDelta = delta.coerceAtLeast(0L)
            // 只记录偏差显著的样本，避免正常节拍把缓冲区占满，挤掉真正有价值的数据
            if (delta >= config.checkTimeRecordDeltaMs) {
                samples.write(
                    CheckTimeSample(
                        seq = samples.nextSeq,
                        sampleUptime = now,
                        expectedInterval = expected,
                        actualInterval = actual,
                    )
                )
            }
        }
        lastTickUptime = now
        handler?.postDelayed(tickRunnable, expected)
    }

    fun snapshotSamples(): List<CheckTimeSample> = samples.snapshot()

    fun stop() {
        handler?.removeCallbacks(tickRunnable)
        handler = null
        thread?.quitSafely()
        thread = null
        lastTickUptime = 0L
    }
}

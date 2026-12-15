package com.anr.trace.stack

import androidx.annotation.Keep

/** 同一消息、线程内连续有效的采样窗口。单次采样也保留窗口，此时采样跨度为 0。 */
@Keep
data class BlockMethodTrace(
    val messageId: Long,
    val threadId: Int,
    val sampleStartUptime: Long,
    /** 首末有效采样相隔的毫秒数。 */
    val sampleDuration: Long,
    /** 窗口在所属快照或批次 samples 中的起点，索引从 0 开始。 */
    val firstSample: Int,
    val sampleCount: Int,
    val methodTrace: List<SampledMethodTrace>,
)

/** 同一调用路径下连续命中至少两次的栈顶片段。 */
@Keep
data class SampledMethodTrace(
    /** 首次命中样本在所属快照或批次字典中的栈 ID。 */
    val stackId: Int,
    /** SDK 只输出栈顶，帧下标固定为 0。 */
    val frameIndex: Int,
    /** 对应 frames[frameIndex] 的原文，保留源码位置或 Native Method。 */
    val frame: String,
    /** 首末下标直接指向所属快照或批次的 samples，包含两端。 */
    val firstSample: Int,
    val lastSample: Int,
    val sampleCount: Int,
    /** 首末命中的 captureUptime 差值，单位毫秒。采样无法确定实际方法进入和退出时间。 */
    val duration: Long,
)

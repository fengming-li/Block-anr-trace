package com.anr.trace

/**
 * ANR 监控配置。
 *
 * 所有阈值都可远端下发覆盖，本地默认值取保守值。
 * 前后台卡死阈值参考业界公开实现的线上验证值（前台 2s / 后台 10s），上线后需按实测校准。
 */
data class AnrMonitorConfig(
    /** 总开关。 */
    val enabled: Boolean = true,
    // ---- 采集：消息时间线 ----
    /** 单条消息执行超过该时长即独立记录，不参与窗口聚合。 */
    val slowMessageThresholdMs: Long = 300L,
    /** 相邻消息间未调度主线程消息达到该时长时，记录一条独立 IDLE 事件。 */
    val idleThresholdMs: Long = 100L,
    /** 短消息的聚合窗口长度。 */
    val aggregateWindowMs: Long = 300L,
    val messageCapacity: Int = 100,
    // ---- 采集：CheckTime ----
    /** 预留调度偏差采集配置；采集器已从监控链路断开，仅修改此值不会启动采集。 */
    val checkTimeEnabled: Boolean = false,
    /** CheckTime 节拍间隔。 */
    val checkTimeIntervalMs: Long = 500L,
    /** 仅当偏差超过该值才记录，避免缓冲区被正常样本占满。 */
    val checkTimeRecordDeltaMs: Long = 150,
    val checkTimeCapacity: Int = 128,

    // ---- 判定：普通卡顿 ----
    /**
     * 主线程卡顿判定阈值。
     *
     * 本监控定位为卡顿 / 耗时方法检测，非 ANR 级别，因此默认阈值取 300ms。
     * 一条主线程消息从开始执行起超过该时长仍未结束，即判定为卡顿并进入疑似（SUSPECT）。
     * 不区分前后台，统一使用该阈值；首次检查直接对齐消息开始时间加本阈值。
     */
    val stuckThresholdMs: Long = 300L,

    // ---- 判定：SIGQUIT 组合证据 ----
    /** 是否启用 Android-only Native SIGQUIT bridge。 */
    val signalAnrEnabled: Boolean = true,
    /** queueBlocked 前台阈值：队首消息到期超过 2 秒。 */
    val foregroundQueueBlockedThresholdMs: Long = 2_000L,
    /** queueBlocked 后台阈值：队首消息到期超过 10 秒。 */
    val backgroundQueueBlockedThresholdMs: Long = 10_000L,
    /** 未命中 queueBlocked 时查询 NOT_RESPONDING 的间隔。 */
    val confirmIntervalMs: Long = 500L,
    /** SIGQUIT 候选等待 NOT_RESPONDING 的最长时间，对齐 Matrix-等经验数据  20 秒窗口。 */
    val signalConfirmTimeoutMs: Long = 20_000L,

    // ---- 快照 ----
    /** 补抓和恢复检查的基础间隔，首次抓栈由 stuckThresholdMs 决定。 */
    val suspectStackIntervalMs: Long = 150L,
    /** 最多补抓次数，另加首次阈值采样；达到上限后仍按当前节拍检查恢复。 */
    val maxSuspectStackSamples: Int = 30,
    /** 队列快照最多记录多少条待处理消息。 */
    val maxPendingQueueItems: Int = 50,
    /** 单次快照耗时上限，超过则记录自监控指标。 */
    val snapshotCostWarningMs: Long = 500L,

    // ---- 上报 ----
    /** 第一条普通 BLOCK 到达后，等待该时长将窗口内事件合并为一个批文件。 */
    val blockBatchWindowMs: Long = 5_000L,
    /** 每次启动最多保存多少个普通 BLOCK 详情，防止异常设备刷量；确认事件不受此限制。 */
    val maxEventsPerLaunch: Int = 500,
    /** 普通 BLOCK 事件采样率，真实 signal 事件不采样。 */
    val blockSampleRate: Float = 1f,

    /** API30+ 初始化后异步读取历史 ANR；不代表当前信号的实时 trace。 */
    val exitInfoEnabled: Boolean = true,
    /** 每次启动最多处理的历史 ANR 数量，内部硬上限为 64。 */
    val maxHistoricalAnrs: Int = 5,
    /** 历史原文最大字节数，超过时明确标记 TRUNCATED；内部硬上限为 4MiB。 */
    val maxExitTraceBytes: Int = 1024 * 1024,

    /** 默认前 3 次补抓按基础间隔，随后 13 次渐增至 500ms，消息执行约 5s 后按 800ms 检查。关闭则固定基础间隔。 */
    val progressiveStackSamplingEnabled: Boolean = true,

    /** 普通同步探针的投递间隔。最多一条在途，间隔或阈值 <= 0 时关闭探针。 */
    val queueProbeIntervalMs: Long = 2_000L,
    /** 主线程探针到期后仍未执行的延迟阈值，与 Message.when 一样基于 uptimeMillis。 */
    val queueDelayThresholdMs: Long = 5_000L,
)

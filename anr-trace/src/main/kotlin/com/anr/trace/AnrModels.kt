package com.anr.trace

import androidx.annotation.Keep
import com.anr.trace.stack.BlockMethodTrace
import com.anr.trace.stack.BlockStackBuffer
import com.anr.trace.stack.StackSample
import com.anr.trace.stack.StackTableEntry

/**
 * ANR 监控的数据模型。
 *
 * 时间轴上的时刻统一使用 [android.os.SystemClock.uptimeMillis]，与 [android.os.Message.when]
 * 同一时间基准；墙钟耗时使用 uptime 差值。CPU 耗时在主线程生成记录时使用
 * [android.os.SystemClock.currentThreadTimeMillis] 滚动采样，单位均为毫秒。
 *
 * 这些模型会被序列化成 JSON 落盘上报，按 docs/ai_context/build-system/r8-serialization.md 的规则，
 * 因走 Gson 反射且不引入 kotlinx.serialization 插件，统一标注 [Keep] 保留运行时结构。
 */

/** 时间线条目类型。 */
@Keep
enum class MessageEventType {
    /** 单条耗时超过阈值的消息，独立记录。 */
    SLOW,

    /** 固定时间窗口内的短消息聚合。 */
    WINDOW,

    /** 相邻两次消息调度之间超过阈值的主线程空闲间隔。 */
    IDLE,

    /** ActivityThread.H 分发的 Activity、Service、Receiver 或 Provider 组件消息。 */
    COMPONENT,
}

/** 最终可落盘事件的状态。 */
@Keep
enum class AnrState {
    /** 已恢复的普通卡顿，不进入真实 ANR 指标。 */
    BLOCK,

    /** SIGQUIT 组合证据成立，或由 ExitInfo 权威确认。 */
    ANR,
}

/** 快照采集时机，与最终事件状态解耦。 */
@Keep
enum class SnapshotReason {
    /** Printer 首次发现消息超过卡顿阈值。 */
    BLOCK_SUSPECT,

    /** Native 刚收到 SIGQUIT、尚未完成组合确认。 */
    SIGNAL_CANDIDATE,

    /** 保留旧版 SIGQUIT 确认快照的原因值，便于读取历史报告。 */
    ANR,

    /** 同步探针在主队列中的投递延迟达到阈值。 */
    QUEUE_DELAY,
}

/** 投递和检查时刻均取自 uptimeMillis，两者之差为检查时探针已等待的毫秒数。 */
@Keep
data class QueueDelayEvidence(
    val scheduledUptime: Long,
    val observedUptime: Long,
    val thresholdMs: Long,
)

/** ANR 确认来源。普通消息超时和队列延迟均为 NONE。 */
@Keep
enum class ConfirmSource {
    /** 通过 ApplicationExitInfo 回捞确认。 */
    EXIT_INFO,

    /** SIGQUIT 到达且主线程队首消息已超过前后台阈值。 */
    SIGQUIT_QUEUE_BLOCKED,

    /** SIGQUIT 到达后在确认窗口内查到自身为 NOT_RESPONDING。 */
    SIGQUIT_NOT_RESPONDING,

    /** SIGQUIT、queueBlocked 与 NOT_RESPONDING 三项证据同时成立。 */
    SIGQUIT_QUEUE_BLOCKED_AND_NOT_RESPONDING,

    /** 未确认，仅用于内存中的候选和普通 BLOCK。 */
    NONE,

    /** 保留旧版枚举以兼容已有调用方；新报告不再用它标识探针。 */
    @Deprecated("通过 event.queueDelay != null 判断队列延迟")
    QUEUE_DELAY,
}

/** SIGQUIT 候选的 Native 侧原始证据。 */
@Keep
data class SignalEvidence(
    val senderPid: Int,
    val senderUid: Int,
    val signalCode: Int,
    val receivedUptimeMillis: Long,
    val forwardedToSignalCatcher: Boolean,
)

/** 队首消息无法参与 blocked 判定时的原因。 */
@Keep
enum class QueueBlockReason {
    BLOCKED,
    NOT_BLOCKED,
    EMPTY,
    INVALID_WHEN,
    REFLECTION_UNAVAILABLE,
    QUEUE_UNAVAILABLE,
}

/** Matrix queueBlocked 规则的结构化判定结果。 */
@Keep
data class QueueBlockEvidence(
    val blocked: Boolean,
    /** 队首 when - now；负值表示已经到期。不可读取时为 null。 */
    val headDelayMillis: Long? = null,
    val thresholdMillis: Long,
    val foreground: Boolean,
    val reason: QueueBlockReason,
    val headMessage: String? = null,
)

/**
 * 主线程时间线上的一条记录。
 *
 * 写入后即不可变：环形缓冲是单写多读结构，不可变条目保证读线程不会看到写了一半的对象。
 * Printer 原始内容仍只存入 [msg]；组件识别仅决定 [type]，模型不额外保存 target、what 或 callback。
 */
@Keep
data class MessageEvent(
    /** 单调递增序号，保证环形缓冲回捞后仍可正确排序。*/
    val seq: Long,
    val type: MessageEventType,
    /** 单条消息的分发起点、聚合窗口起点或调度空档起点，使用 uptimeMillis。 */
    val startUptime: Long,
    /** 消息分发序号；WINDOW=-1、IDLE=-2，其他非消息记录为 0。 */
    val messageId: Long = 0L,
    /** 本条记录包含的原始消息数：独立消息为 1，WINDOW 为聚合数量，IDLE 为 0。 */
    val count: Int = 0,
    /**
     * 主线程滚动 CPU 增量可能包含前序任务。SLOW/COMPONENT 以 [wallDuration] 为上限估算。
     * 拆分产生的前序 WINDOW 及快照中的未关闭 WINDOW 为 -1（未知），IDLE 固定为 0。
     */
    val cpuDuration: Long = 0L,
    /** SLOW/COMPONENT 为本次分发耗时，WINDOW 为聚合区间时长，IDLE 为调度空档时长。 */
    val wallDuration: Long = 0L,
    /** Looper Printer 分发原文；WINDOW 仅保留窗口首条短消息，IDLE 为 null。 */
    val msg: String? = null,
)

/**
 * 一次线程调度偏差观测。
 *
 * 用固定节拍的子线程测量实际间隔与期望间隔的差值，偏差持续偏大说明线程拿不到 CPU，
 * 即系统负载高，而不是我们的代码慢。
 */
@Keep
data class CheckTimeSample(
    val seq: Long,
    val sampleUptime: Long,
    val expectedInterval: Long,
    val actualInterval: Long,
) {
    /** 调度偏差，恒 >= 0。 */
    val delta: Long get() = (actualInterval - expectedInterval).coerceAtLeast(0L)
}

/** 队列中尚未执行的消息（时间线的「将来」部分）。 */
@Keep
data class QueueItem(
    /** 相对当前时刻的到期情况：负值表示已到期多久仍未被处理。 */
    val whenRelative: Long,
    val targetClass: String?,
    val what: Int,
    val callbackClass: String?,
    /** 是否为同步屏障消息，屏障会挡住后续消息造成主线程假死。 */
    val isBarrier: Boolean,
)

/** 单个线程的快照，自行组装，不依赖 hook 系统 trace。 */
@Keep
data class ThreadSnapshot(
    val tid: Int,
    val name: String,
    val javaState: String,
    /** /proc 中的线程状态：R 运行、S 可中断睡眠、D 不可中断睡眠。 */
    val procState: String? = null,
    /** schedstat：实际在 CPU 上运行的累计时间（纳秒）。 */
    val schedRunning: Long = 0L,
    /** schedstat：在就绪队列等待 CPU 的累计时间（纳秒），显著大于 running 说明在等 CPU。 */
    val schedRunnableWait: Long = 0L,
    val stack: List<String> = emptyList(),
    /**
     * 抓该栈时主线程正在执行的消息分发序号（对应 [MessageEvent.messageId]）。
     *
     * 用于把卡顿期间的栈序列与具体耗时消息关联；0 表示未知（如主线程空闲或非主线程栈）。
     */
    val boundMessageId: Long = 0L,
    /** 实际抓取该栈的起始 uptime
     */
    val captureUptime: Long? = null,
    /** 与 [captureUptime] 同次读取的墙钟毫秒；绝对时间
     * 用来报告档次卡顿，堆栈的现场时间.
     */
    val captureWallTime: Long? = null,
    /** 仅属于 timeout 检查所产生的样本：任务计划执行和实际进入的 uptime（ms）。 */
    val timeoutDueUptime: Long? = null,
    val timeoutEnteredUptime: Long? = null,
)

/** 首采定位的消息；保留原始 Printer 内容，耗时随后续观测和结束记录更新。 */
@Keep
data class CurrentMessage(
    val startUptime: Long,
    /** 执行时长（ms）：补采推进到最近观测；恢复收口后为完整耗时，未取得结束记录时为下界。 */
    val elapsed: Long,
    val msg: String?,
    /** 消息分发序号，对应 [MessageEvent.messageId]，便于把当前消息与抓到的栈关联。 */
    val messageId: Long = 0L,
)

/** 某一时刻的完整现场。 */
@Keep
data class AnrSnapshot(
    /** 快照原因：疑似阶段抓的，还是确认后抓的。 */
    val reason: SnapshotReason,
    val captureUptime: Long,
    val captureWallTime: Long,
    /** 抓取快照自身耗时，用于自监控。 */
    val captureCostMs: Long = 0L,
    val currentMessage: CurrentMessage? = null,
    val messages: List<MessageEvent> = emptyList(),
    val pendingQueue: List<QueueItem> = emptyList(),
    /** 首采和补抓统一使用堆栈字典，保留每次观测的时间和调度状态。 */
    val stackEncoding: String = BlockStackBuffer.ENCODING,
    val stackTable: List<StackTableEntry> = emptyList(),
    val samples: List<StackSample> = emptyList(),
    /** BLOCK 落盘时提取的连续命中的栈顶片段，首末索引直接指向本快照 samples。 */
    val methodTraces: List<BlockMethodTrace> = emptyList(),
) {
    // 历史快照可能没有字典字段，Gson 反射构造时保留空集合默认值。
    private constructor() : this(SnapshotReason.BLOCK_SUSPECT, 0L, 0L)
}

/** 正常检查刷新的基线。时间为 uptime 毫秒，运行和就绪等待时间为各线程的累计纳秒数。 */
@Keep
data class SchedulingBaselineSample(
    val observedUptime: Long,
    val lateMs: Long,
    val detectorRunningNs: Long?,
    val detectorWaitNs: Long?,
    val mainRunningNs: Long?,
    val mainWaitNs: Long?,
)

/** anr-detector 最近一次迟到检查。时刻为 uptime 毫秒，两条线程的调度增量均为纳秒。 */
@Keep
data class DetectorScheduling @JvmOverloads constructor(
    /** 回调实际进入时刻减去计划执行时刻，不含本轮抓栈和读取调度计数的耗时。 */
    val lateMs: Long,
    val baselineUptime: Long?,
    val observedUptime: Long,
    /** 检测线程在观测窗口内实际运行和就绪等待 CPU 的时间。 */
    val deltaSchedRunningNs: Long?,
    val deltaSchedRunnableWaitNs: Long?,
    /** 主线程在相同采样轮次之间实际运行和就绪等待 CPU 的时间。 */
    val mainThreadDeltaSchedRunningNs: Long? = null,
    val mainThreadDeltaSchedRunnableWaitNs: Long? = null,
    /** 迟到前最近三次正常基线，按时间从早到晚排列。没有历史时省略。 */
    val baselineHistory: List<SchedulingBaselineSample>? = null,
    /** 迟到检查时检测线程的 nice 值、调度组路径和允许使用的 CPU 列表。 */
    val detectorNice: Int? = null,
    val detectorCgroup: String? = null,
    val detectorCpusAllowed: String? = null,
)

/** 一次判定流程的完整结果。 */
@Keep
data class AnrEvent(
    val eventId: String,
    val processName: String,
    val state: AnrState,
    val confirmSource: ConfirmSource,
    /** 触发时的场景标识，便于聚类。 */
    val scene: String? = null,
    val foreground: Boolean = true,
    /** SIGQUIT 原始信息；普通 BLOCK / ExitInfo 事件为空。 */
    val signalEvidence: SignalEvidence? = null,
    /** 收到 SIGQUIT 瞬间的主线程队首 blocked 证据。 */
    val queueBlockEvidence: QueueBlockEvidence? = null,
    val snapshots: List<AnrSnapshot> = emptyList(),
    val meta: EventMeta = EventMeta(),
    /** 当前 ANR 的系统摘要；历史原始 ART trace 由独立 ANR_EXIT 报告承载。 */
    val systemAnrInfo: SystemAnrInfo? = null,
    /** 信号接收时或 BLOCK 采样时绑定的消息，仅在本次监控会话内有效。 */
    val messageId: Long? = null,
    /** 首次组装的墙钟时间，系统摘要补写时沿用，不能覆盖现场采样时刻。 */
    val createdWallTime: Long = System.currentTimeMillis(),
    val queueDelay: QueueDelayEvidence? = null,
    val detectorScheduling: DetectorScheduling? = null,
)

/** 普通 BLOCK 的固定时间窗口批次；栈通过 boundMessageId 关联共享 messages。 */
@Keep
data class BlockBatch(
    val batchId: String,
    val processName: String,
    val createdWallTime: Long,
    val meta: EventMeta,
    val events: List<ReportEvent>,
    /** 与独立卡顿共用 BLOCK，批次通过 batchId 识别，即使只有一条事件。 */
    val reportKind: String = AnrState.BLOCK.name,
    /** 批次内按 seq 合并后的主线程消息时间线。 */
    val messages: List<MessageEvent>,
    /** 每次卡顿首次现场的当前消息，按 messageId 与 samples 关联。 */
    val currentMessages: List<CurrentMessage>,
    /** 字典只去重内容，samples 保留每次采样及其动态状态。 */
    val stackTable: List<StackTableEntry>,
    val samples: List<StackSample>,
    val stackEncoding: String = "DICTIONARY_V1",
    /** 分窗口的连续命中的栈顶片段，首末索引直接指向本批次 samples。 */
    val methodTraces: List<BlockMethodTrace> = emptyList(),
)

/** 采集侧元信息，用于判断数据可信度与自监控。 */
@Keep
data class EventMeta(
    val libVersion: String = AnrMonitorVersion.VALUE,
    /** 实际生效的采集通道。 */
    val channel: String = "NONE",
    val androidSdk: Int = 0,
    /** 事件发生时宿主的构建信息。未关联的历史事件不能使用当前安装版本。 */
    val buildType: String = "unknown",
    val versionName: String = "unknown",
    val versionCode: Long = 0L,
)

/** 库版本号，随协议变更递增，便于后端区分数据格式。 */
internal object AnrMonitorVersion {
    const val VALUE: String = BuildConfig.ANR_TRACE_VERSION
}

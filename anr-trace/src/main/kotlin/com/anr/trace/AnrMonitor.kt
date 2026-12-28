package com.anr.trace

import android.app.Activity
import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import com.anr.trace.anr.SignalAnrDetector
import com.anr.trace.block.SnapshotCapturer
import com.anr.trace.block.StuckDetector
import com.anr.trace.report.AnrEventStorage
import com.anr.trace.report.AnrReportIds
import com.anr.trace.report.SnapshotFormatter
import com.anr.trace.timeline.LooperCollector
import com.anr.trace.timeline.MainThreadTimeline
import com.anr.trace.utils.AnrLog
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * ANR 监控库对外入口。
 *
 * 设计主线：不追求「ANR 那一刻的堆栈」，而是自己掌握时机、并把主线程的过去与运行环境
 * 完整记录下来。线上 ANR 日志大量落在 nativePollOnce 的根因是**抓晚了**——系统在超时判定
 * 成立后才 dump，那时元凶消息往往已经执行结束。
 *
 * 两类证据，按优先级：
 * 1. **时机**：主线程卡住 2s 即抓现场，不等系统认定（[StuckDetector]）。
 * 2. **过去**：常态持续记录主线程消息时间线（[MainThreadTimeline]）。
 *
 * 历史 ANR 原文由 [AnrEventStorage] 基于 ApplicationExitInfo 回捞，历史退出时间与本次回捞时间分开记录。
 *
 * 使用方式：
 * ```kotlin
 * AnrMonitor.init(application)
 * AnrMonitor.addListener { event -> /* 上报 */ }
 * ```
 */
object AnrMonitor {

    private const val TAG = "AnrMonitor"

    /** 事件文件保留时长，超过则清理，避免上报失败的数据长期占用磁盘。 */
    private const val EVENT_FILE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    @Volatile
    private var initialized = false

    @Volatile
    private var config: AnrMonitorConfig = AnrMonitorConfig()

    private var timeline: MainThreadTimeline? = null
    private var collector: LooperCollector? = null
    private var detector: StuckDetector? = null
    private var signalDetector: SignalAnrDetector? = null
    private var storage: AnrEventStorage? = null
    private var application: Application? = null

    private val listeners = mutableListOf<(AnrEvent) -> Unit>()

    /** 前台 Activity 计数，用于区分前后台阈值。 */
    @Volatile
    private var resumedCount = 0

    @Volatile
    private var currentScene: String? = null

    /**
     * 初始化。需在 [Application.onCreate] 中尽早调用以覆盖启动期 ANR，
     * 自身耗时应控制在毫秒级。
     */
    @JvmStatic
    @JvmOverloads
    fun init(application: Application, config: AnrMonitorConfig = AnrMonitorConfig()) {
        if (initialized || !config.enabled) return
        initialized = true
        this.config = config
        runCatching { setup(application) }.onFailure { error ->
            // 监控库自身异常绝不能影响宿主，初始化失败即整体停用
            AnrLog.v("init failed, monitor disabled: ${error.javaClass.simpleName}")
            stop()
        }
    }

    private fun setup(application: Application) {
        this.application = application
        application.registerActivityLifecycleCallbacks(ForegroundTracker)

        val newTimeline = MainThreadTimeline(config)
        // 快照不再消费 CheckTime 样本，因此断开采集器接入，避免启动无消费方的周期计时。
        val newStorage = AnrEventStorage(application, config)
        val capturer = SnapshotCapturer(
            config = config,
            timeline = newTimeline,
        )
        val newCollector = LooperCollector(
            timeline = newTimeline,
        )
        val signalRef = AtomicReference<SignalAnrDetector?>(null)
        // 两个检测器共享一次包信息查询，初始化时不阻塞主线程。
        val hostMeta by lazy { readHostMeta(application) }
        val metaProvider = {
            val signal = signalRef.get()
            hostMeta.copy(
                channel = "${newCollector.channelName}+${signal?.channelName ?: "SIGQUIT_UNAVAILABLE"}",
            )
        }
        // 关联范围与时间线生命周期一致，重启或重新初始化后复用的消息序号不能串联。
        val reportIds = AnrReportIds()
        val newDetector = StuckDetector(
            reportIds = reportIds,
            context = application,
            config = config,
            timeline = newTimeline,
            capturer = capturer,
            foregroundProvider = ::isForeground,
            sceneProvider = { currentScene },
            metaProvider = metaProvider,
            onEvent = ::handleEvent,
            onConfirmedBlock = ::handleConfirmedBlock,
        )
        val newSignalDetector = SignalAnrDetector(
            context = application,
            config = config,
            foregroundProvider = ::isForeground,
            sceneProvider = { currentScene },
            metaProvider = metaProvider,
            reportIds = reportIds,
            messageIdProvider = newTimeline::messageIdAtSignal,
            onSignalConfirmed = newDetector::onSignalConfirmed,
            onAnrReport = ::handleCurrentAnrReport,
        )
        signalRef.set(newSignalDetector)

        timeline = newTimeline
        storage = newStorage
        collector = newCollector
        detector = newDetector
        signalDetector = newSignalDetector

        // 先启动持续检查链，再安装 Printer；空闲检查会自行发现后续发布的消息目标。
        newDetector.start()
        newCollector.install()
        // Native bridge 可能立即回调，安装前必须保证 Stuck 命令队列已经可用。
        newSignalDetector.start()

        // 只排队：目录初始化、扫描和删除由存储线程执行，不占用 Application.onCreate。
        newStorage.cleanExpired(EVENT_FILE_MAX_AGE_MS)

        // 历史回捞复用存储队列，信号线程需要及时检查收到 SIGQUIT 时的主线程现场。
        newStorage.enqueueHistoricalAnrs()

        AnrLog.v("initialized, channel=${newCollector.channelName}+${newSignalDetector.channelName}")
    }

    @Suppress("DEPRECATION")
    private fun readHostMeta(application: Application): EventMeta {
        val meta = EventMeta(
            androidSdk = Build.VERSION.SDK_INT,
            buildType = HostBuildType.fromApplicationFlags(application.applicationInfo.flags),
        )
        return runCatching {
            val info = application.packageManager.getPackageInfo(application.packageName, 0)
            meta.copy(
                versionName = info.versionName ?: meta.versionName,
                versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    info.versionCode.toLong()
                },
            )
        }.getOrDefault(meta)
    }

    private fun handleEvent(event: AnrEvent) {
        dispatchEvent(event, applyBlockSampling = true)
    }

    private fun handleCurrentAnrReport(event: AnrEvent, completed: Boolean) {
        // 首次先保存确认依据；只有系统摘要完成或超时才通知 listener，避免同一 ANR 重复计数。
        storage?.saveCurrentAnr(event)
        if (completed) {
            synchronized(listeners) { listeners.toList() }.forEach { listener ->
                runCatching { listener(event) }.onFailure {
                    AnrLog.v("ANR listener failed: ${it.javaClass.simpleName}")
                }
            }
        }
    }

    /** 最终 ANR 确认触发的 Stuck 历史必须落盘，不参与普通 BLOCK 采样。 */
    private fun handleConfirmedBlock(event: AnrEvent) {
        dispatchEvent(event, applyBlockSampling = false)
    }

    private fun dispatchEvent(event: AnrEvent, applyBlockSampling: Boolean) {
        runCatching {
            // 普通卡顿事件量大，按采样率上报；ANR 确认触发的历史 BLOCK 强制保存。
            if (BlockEventSampling.shouldDrop(
                    event = event,
                    applyBlockSampling = applyBlockSampling,
                    blockSampleRate = config.blockSampleRate,
                    sampleProvider = Random::nextFloat,
                )
            ) {
                return
            }
            if (EventPersistencePolicy.shouldSaveImmediately(event, applyBlockSampling)) {
                storage?.enqueueImmediateBlock(event)
            } else {
                storage?.enqueueOrdinaryBlock(event)
            }
            synchronized(listeners) { listeners.toList() }.forEach { it(event) }
        }.onFailure {
            AnrLog.v("handle event failed: ${it.javaClass.simpleName}")
        }
    }

    @JvmStatic
    fun addListener(listener: (AnrEvent) -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    @JvmStatic
    fun removeListener(listener: (AnrEvent) -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    /** 待上报的事件文件，由上层读取上报后自行删除。 */
    @JvmStatic
    fun pendingEventFiles(): List<java.io.File> = storage?.pendingFiles() ?: emptyList()

    @JvmStatic
    fun deleteEventFile(file: java.io.File) {
        storage?.delete(file)
    }

    @JvmStatic
    fun isForeground(): Boolean = resumedCount > 0

    /**
     * 把事件渲染成按时间排序的可读文本，用于本地排查与验证阶段人工核对。
     *
     * 按快照呈现消息时间线、待处理队列与线程现场，便于回放主线程执行情况。
     */
    @JvmStatic
    fun formatEvent(event: AnrEvent): String = buildString {
        appendLine("### AnrEvent ${event.eventId} state=${event.state} source=${event.confirmSource}")
        appendLine("process=${event.processName} scene=${event.scene} foreground=${event.foreground}")
        appendLine("channel=${event.meta.channel}")
        event.queueDelay?.let { delay ->
            appendLine("queueDelay threshold=${delay.thresholdMs}ms " +
                "scheduled=${delay.scheduledUptime} observed=${delay.observedUptime}")
        }
        event.signalEvidence?.let {
            appendLine(
                "signal sender=${it.senderPid}/${it.senderUid} code=${it.signalCode} " +
                    "uptime=${it.receivedUptimeMillis} forwarded=${it.forwardedToSignalCatcher}",
            )
        }
        event.queueBlockEvidence?.let {
            appendLine(
                "queueBlocked=${it.blocked} delay=${it.headDelayMillis} " +
                    "threshold=${it.thresholdMillis} reason=${it.reason}",
            )
        }
        event.snapshots.forEach { appendLine(SnapshotFormatter.format(it)) }
    }

    /** 停止监控并恢复所有系统 hook。 */
    @JvmStatic
    fun stop() {
        runCatching { signalDetector?.stop() }
        runCatching { collector?.uninstall() }
        runCatching { detector?.stop() }
        // 采集线程停止后再 flush，避免 close 之后又有普通 BLOCK 入队。
        runCatching { storage?.close() }
        runCatching { application?.unregisterActivityLifecycleCallbacks(ForegroundTracker) }
        signalDetector = null
        collector = null
        detector = null
        timeline = null
        storage = null
        application = null
        resumedCount = 0
        currentScene = null
        initialized = false
    }

    private object ForegroundTracker : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityResumed(activity: Activity) {
            resumedCount++
            currentScene = activity.javaClass.simpleName
        }

        override fun onActivityPaused(activity: Activity) {
            if (resumedCount > 0) resumedCount--
        }

        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}

internal object HostBuildType {
    fun fromApplicationFlags(flags: Int): String =
        if (flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) "debug" else "release"
}

internal object EventPersistencePolicy {
    fun shouldSaveImmediately(event: AnrEvent, applyBlockSampling: Boolean): Boolean =
        event.state == AnrState.ANR || !applyBlockSampling
}

internal object BlockEventSampling {
    fun shouldDrop(
        event: AnrEvent,
        applyBlockSampling: Boolean,
        blockSampleRate: Float,
        sampleProvider: () -> Float,
    ): Boolean = applyBlockSampling &&
        event.state == AnrState.BLOCK &&
        sampleProvider() > blockSampleRate
}

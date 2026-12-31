# BlockAnrTrace

[English](README.md) · **简体中文**

**ANR 发生前，主线程在做什么？**

BlockAnrTrace 是一个 Android 性能监控库，通过渐进式栈采样、消息时间线和 CPU 调度分析，帮助开发者定位主线程卡顿和 ANR。

等到系统抓栈时，主线程可能已经回到 `nativePollOnce`。BlockAnrTrace 在消息执行期间多次采集主线程 Java 栈。匹配成功后，你可以通过同一个事件 ID 对照卡顿时的采样、实时 ANR 判定依据和系统保留的线程记录。

Android 8.0+（API 26）· arm64-v8a / armeabi-v7a · 本地 JSON 报告 · [Apache-2.0](LICENSE)

[快速接入](#快速接入) · [工作原理](#工作原理) · [报告解读](docs/reports.zh-CN.md) · [读取和上报](#读取和上报)

## 核心能力

| 能力 | 能看到什么 |
| --- | --- |
| 主线程卡顿检测 | 默认在单条消息执行达到 300 ms 时开始抓栈，持续卡顿时多次补采。结合消息耗时和线程状态，定位计算、等锁或同步 Binder 调用的位置。 |
| 消息时间线 | 按时间查看慢消息、组件消息、短消息数量和空闲间隔，还原卡顿前后主线程的工作顺序。 |
| 方法耗时估算 | 同一条消息连续采到相同调用栈时，给出首次到末次命中的时间跨度，帮助筛选值得排查的方法。 |
| 消息队列延迟检测 | 100 条各执行 100 ms 的任务，能让一次点击等待 10 秒。即使每条任务都短于卡顿阈值，同步探针也能发现队列积压。 |
| 实时 ANR 检测 | 收到外部 SIGQUIT 后，结合队首超时或系统未响应状态记录判定依据。匹配到同一条消息时，可直接关联已有的卡顿报告。 |
| 历史 ANR 追溯 | Android 11 及以上可在下次启动时读取退出记录。系统保留了 ART trace 时，还能查看其他线程的调用栈。 |
| 线程调度分析 | 在设备允许读取时，查看主线程实际运行和排队等待 CPU 的时间。检测线程严重迟到时，报告会额外记录它的调度数据。 |

## 快速接入

### 1. 引入依赖

1.0.0 发布并同步到 Maven Central 后，确认项目的 `settings.gradle.kts` 已配置 `google()` 和 `mavenCentral()`，在应用模块的 `build.gradle.kts` 中添加依赖。

```kotlin
dependencies {
    implementation("io.github.fengming-li:block-anr-trace:1.0.0")
}
```

### 2. 初始化

在应用的 `Application.onCreate()` 中尽早调用一次。

```kotlin
import android.app.Application
import com.anr.trace.AnrMonitor

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AnrMonitor.init(this)
    }
}
```

已有 `Application` 时直接添加初始化调用。新建时在清单的 `<application>` 上设置 `android:name=".MyApplication"`。多进程应用可参考 [DemoApplication](app/src/main/kotlin/com/anr/trace/demo/DemoApplication.kt)，仅在主进程初始化。

### 3. 验证接入

调试时可在初始化后添加监听，查看实时卡顿和 ANR 事件。

```kotlin
AnrMonitor.addListener { event ->
    android.util.Log.d("BlockAnrTrace", "${event.state} ${event.eventId}")
}
```

在调试页面复现一次超过 300 ms 的主线程阻塞。恢复后，在 Logcat 中搜索 `BlockAnrTrace`，记下 `BLOCK` 后的事件 ID。普通卡顿默认合批写入，等待约 5 秒后在应用私有目录 `files/anr_events/` 查看 JSON，用 `events[].eventId` 找到本次事件。

## 工作原理

### 消息时间线与队列延迟

一条消息执行太久，或大量短任务排在前面，都可能让界面失去响应。BlockAnrTrace 通过主线程 Looper 记录每条消息的分发起止时间，同时向同一个队列投递同步探针。

![主线程持续记录消息时间线。若探针在 5 秒后仍未执行，检测线程会采集主线程栈、近期消息记录和可读取的待处理消息。](docs/images/message-queue.png)

默认情况下，检测线程在探针入队 5 秒后检查它是否已执行。即使每条消息都在 300 ms 内完成，只要探针仍在排队，也会生成一份 `QUEUE_DELAY` 快照。同一次持续积压只记录一次。

### 从堆栈采样定位关键方法

默认情况下，单条消息执行到 300 ms 仍未结束时，检测线程首次采集主线程栈。若这条消息仍在执行，接下来每隔 150 ms 补采一次，连续补采三次后逐步拉长间隔。

![一条消息执行了 850 ms，在 300、450 和 600 ms 连续命中栈 A，栈顶方法的估算耗时为 300 ms。栈 B 在 750 ms 只出现一次。](docs/images/stack-sampling.png)

图中的消息执行了 850 ms。连续三次采到的完整调用栈相同，栈顶都是 `decodeImage()`，因此 `methodTrace` 记录从首次到末次命中的 **300 ms**。仅凭这些采样无法判断方法是连续执行还是被反复调用。只命中一次的栈仍会保留在原始样本中，但不估算方法耗时。

## 读取和上报

BlockAnrTrace 将报告保存在本地，上传由宿主应用负责。可在后台任务中使用已有的上传服务，确认成功后删除对应文件。

```kotlin
import com.anr.trace.AnrMonitor
import java.io.File

fun uploadPendingReports(upload: (File) -> Boolean) {
    for (file in AnrMonitor.pendingEventFiles()) {
        if (upload(file)) AnrMonitor.deleteEventFile(file)
    }
}
```

监听回调可能早于文件写入，历史 ANR 也会在启动后异步补充。建议定期扫描待上报文件，避免在监听回调里等待文件或执行网络请求。SDK 启动时会清理超过 7 天的报告。

## 常用配置

需要调整默认值时，在 `Application.onCreate()` 中把默认初始化调用替换为以下代码。

```kotlin
AnrMonitor.init(
    this,
    com.anr.trace.AnrMonitorConfig(
        stuckThresholdMs = 500L,
        queueDelayThresholdMs = 5_000L,
        blockSampleRate = 0.2f,
    ),
)
```

这个示例将首次抓栈阈值改为 500 ms，保留 5 秒的队列探针，并按 20% 采样普通卡顿报告。默认采样率为 100%。ANR 及其确认时单独保存的卡顿记录不受普通卡顿采样率限制。

更多选项见 [AnrMonitorConfig](anr-trace/src/main/kotlin/com/anr/trace/AnrMonitorConfig.kt)。

## 问题反馈

[提交 Issue](https://github.com/fengming-li/Block-anr-trace/issues/new) 时，请附上 BlockAnrTrace 版本、Android API 级别、设备型号和复现步骤。排查漏采时，请附上消息耗时和采样时间。分享报告片段前，请移除个人信息、令牌和应用内部敏感信息。

## 许可证

BlockAnrTrace 采用 [Apache License 2.0](LICENSE)。

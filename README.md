# AnrTrace

AnrTrace 是用于定位 Android 主线程卡顿和 ANR 的 SDK。它把主线程正在处理的消息与当时的 Java 调用栈关联起来，帮助开发者查到耗时方法、等锁位置和同步 Binder 调用点。遇到 ANR 时，可以把这些现场与系统确认依据、进程退出后留存的线程 trace 对照。

## 能定位哪些问题

| 问题 | 从报告中看什么 |
| --- | --- |
| 单条消息执行过久 | 在时间线找到耗时的消息，查看多次采样中反复出现的调用，例如主线程上的计算或同步 I/O。`methodTraces` 给出连续命中同一栈顶的采样跨度，可用于估算耗时。 |
| 连续多条慢消息 | 按 `messageId` 分别查看每次分发的耗时和调用栈，找出哪些回调连续占用了主线程。 |
| 短消息堆积 | 同步探针排队超时会生成 `QUEUE_DELAY` 报告。结合时间线中 `WINDOW` 的消息数、采样时正在执行的消息及可读取的待处理队列，判断主线程是否在连续处理大量短任务。 |
| 锁竞争、线程等待 | 主线程样本中的 `BLOCKED` 可帮助定位进入同步块时的等锁位置。`WAITING`、`TIMED_WAITING` 配合 `wait`、`await` 等栈帧可定位显式等待点。要追查持锁线程，可对照系统留存的线程 trace。 |
| 同步 Binder 调用阻塞 | 从主线程栈中的 Binder 代理方法向调用方回溯，定位发起同步调用的业务代码。若要确认跨进程互等，还需结合服务端线程栈或回调日志核对等待关系。 |
| 主线程就绪但迟迟得不到 CPU | 设备允许读取调度统计时，可比较相邻样本中 `schedRunning` 和 `schedRunnableWait` 的增量，查看这段时间主线程实际运行了多久、在就绪队列等了多久。 |

### 在设备上验证队列延迟报告（含截图）

下图记录了一次短消息堆积。主线程连续处理了 100 条消息，每条约 100 ms，整批耗时 10.159 秒。「最近监控事件」显示 `BLOCK · QUEUE_DELAY`。

<p align="center">
  <a href="docs/images/main-queue-flood.png"><img src="docs/images/main-queue-flood.png" width="360" alt="主线程处理 100 条短消息耗时 10.159 秒，最近监控事件显示 BLOCK · QUEUE_DELAY"></a>
</p>

开启队列延迟探针后，选择「主线程洪峰」。出现 `BLOCK · QUEUE_DELAY` 时，用页面上的事件 ID 在报告目录中找到本次采样。

```sh
adb shell run-as com.anr.trace.demo ls files/anr_events
```

报告的 `meta.buildType` 取代原来的顶层 `type`，按宿主的可调试标记区分 `debug` 和 `release`。`meta.versionName` 和数字字段 `meta.versionCode` 来自宿主安装包。`ANR_EXIT` 从匹配的实时 ANR 恢复原构建信息。无法确定时，字符串字段为 `unknown`，版本号为 `0`。

## 如何定位一次 ANR

1. **确认触发依据。** 在 `reportKind = ANR` 的报告里查看 `events[].confirmSource`。SDK 收到外部 `SIGQUIT` 后，若发现主队列队首已超时，或查到本进程处于 `NOT_RESPONDING`，就记录实时 ANR。系统摘要可用时，`systemAnrInfo.shortMsg` 和 `longMsg` 提供系统记录的原因和上下文。
2. **找到当时执行的代码。** 如果信号关联到了已采样的主线程消息，用同一 `eventId` 找到对应的 BLOCK 记录。用 `messageId` 匹配 `samples[].boundMessageId`，再用样本的 `stackId` 到 `stackTable` 查完整栈。例如，多个样本都停在同一 Binder 代理方法时，沿栈找到第一个业务调用方，就能定位是哪段代码在主线程同步等返回。
3. **补看其他线程。** Android 11（API 30）及以上可在应用后续启动时通过 `ApplicationExitInfo` 回捞历史 ANR。打开 `reportKind = ANR_EXIT` 的报告，查看 `exitInfo` 和 `trace.status`。系统保留了 ART trace 时，可在 `trace.text` 中对照其他线程的栈。若 `events[].associationStatus` 为 `MATCHED_ART_TIME`，该历史报告与实时报告共用同一 `eventId`。如果 ANR 后应用恢复，随后因其他原因退出，库会用系统保留的 ART 原文核对进程名、PID 和实时 ANR 时间。唯一匹配时补回报告，`exitInfo.subsequentExitReason` 记录实际退出原因。

## 卡顿报告怎么看

- **检测线程回调迟到。** `anr-detector` 首次检查时读取自身和主线程的调度计数，之后在距上次读数满 10 秒的首次正常检查中刷新基线。定时检查比计划晚至少 5 秒时立即更新。若该检查正在采集或收口一条 BLOCK，报告在 `events[].detectorScheduling` 中保留这条事件最近一次迟到的观测，即使当次没有补抓到栈。

  `lateMs` 是回调实际进入时刻减去计划执行时刻的毫秒数，不包含本轮抓栈耗时。若该次检查留下了栈样本，可用对应的 `timeoutEnteredUptime - timeoutDueUptime` 核对。`deltaSchedRunningNs` 和 `deltaSchedRunnableWaitNs` 分别是检测线程从 `baselineUptime` 到 `observedUptime` 实际使用 CPU 和就绪等待 CPU 的纳秒数。同一轮采样中的 `mainThreadDeltaSchedRunningNs` 和 `mainThreadDeltaSchedRunnableWaitNs` 分别记录主线程的这两项增量。`observedUptime - baselineUptime` 是调度计数的观测窗口（毫秒），可能比 `lateMs` 更长。任一线程缺少有效基线或计数回退时，报告省略该线程的增量。

  只有迟到检查关联到 BLOCK 时，才会额外读取检测线程的 `detectorNice`（nice 值）、`detectorCgroup`（优先取 `cpu` 控制器路径，其次取 `cpuset`，最后取 cgroup v2 统一路径）和 `detectorCpusAllowed`（允许使用的 CPU 编号，如 `0-1`）。这三项反映采集时刻的状态，无法据此断定整个迟到期间的调度条件。读取失败的字段会单独省略。

  `events[].detectorScheduling.baselineHistory` 按时间从早到晚保存迟到前最近 3 次正常基线（`lateMs < 5000`），没有历史时省略。`observedUptime` 是读取时刻，`lateMs` 是回调比计划晚到的毫秒数。`detectorRunningNs`、`detectorWaitNs`、`mainRunningNs`、`mainWaitNs` 是两个线程的累计计数，比较相邻两条的差值可了解迟到前的 CPU 使用和就绪等待情况。连续迟到时，增量起点会更新，历史列表不会被迟到读数覆盖。

- **消息执行超时。** 一次分发达到 `stuckThresholdMs`（默认 300 ms）时开始采主线程栈，持续卡顿时渐进补抓。普通卡顿恢复后默认按 5 秒窗口合并到 `BLOCK-<批次ID>.json`。批次和独立卡顿的 `reportKind` 都是 `BLOCK`，有 `batchId` 即为批次，即使只有一个事件。批次中的 `messages`、`samples` 和 `stackTable` 可用于还原同一条消息执行期间的栈变化。
- **消息排队超时。** `queueDelayThresholdMs` 同时决定同步探针的投递周期和超时阈值，默认 5 秒，设为 0 或负数可关闭。探针到期仍在排队时采一次现场，单独写入 `BLOCK-<事件ID>.json`，沿用普通 BLOCK 的采样率和启动配额。连续超时只采一次，检测到探针已执行后可记录下一次阻塞。

`reportKind = BLOCK` 且存在顶层 `queueDelay` 对象表示**主队列中的同步探针等到了阈值**。此时 `events[].confirmSource = NONE`，快照的 `reason` 仍为 `QUEUE_DELAY`。先用 `queueDelay.observedUptime - queueDelay.scheduledUptime` 算出检查时已等待的毫秒数，再看 `snapshots[].messages` 和主线程栈，判断这段时间是一条长消息占用主线程，还是多条短消息连续执行。

执行超时的 BLOCK 在补采时根据同一消息的采样时间和消息起点维护耗时估值，首采快照保持不变。生成报告时，检测线程按 `messageId` 和消息起点匹配结束记录。匹配成功就用 `wallDuration` 校正 `currentMessage.elapsed`（合批后为 `currentMessages[].elapsed`），否则沿用补采估值。没有有效补采时保留首采耗时。快照的 `captureUptime` / `captureWallTime` 仍表示首采时间，各次采样时间保留在 `samples` 中。

## 发布与接入

在 SDK 项目执行下列任务，将 Release AAR、源码包和依赖元数据写入根目录下的 `build/repo`。

```sh
./gradlew :anr-trace:publishReleasePublicationToLocalRepository
```

假定宿主与 AnrTrace 目录平级，在宿主 settings.gradle.kts 的依赖仓库中添加本地仓库。

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("../AnrTrace/build/repo") }
    }
}
```

也可以执行 `./gradlew :anr-trace:publishToMavenLocal`，再在宿主仓库中加入 `mavenLocal()`。

在宿主模块的 build.gradle.kts 中添加依赖。如已有同一 SDK 的源码模块依赖，请先移除该依赖，避免重复类。

```kotlin
dependencies {
    implementation("com.anr.trace:block-anr-trace:0.45.0")
}
```

### 初始化

在主进程 Application.onCreate 中尽早调用。多进程应用由宿主先判断当前进程。若宿主已通过插件自动初始化，跳过手动调用。

```kotlin
import android.app.Application
import com.anr.trace.AnrMonitor

class DemoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AnrMonitor.init(this)
    }
}
```

报告保存在应用私有目录 `files/anr_events/`。宿主可在后台线程调用 `AnrMonitor.pendingEventFiles()` 获取文件列表，自行读取或上报后，再用 `AnrMonitor.deleteEventFile(file)` 删除已处理的文件。

## 本地构建与验证

SDK 最低支持 API 26，Native 库支持 `arm64-v8a` 和 `armeabi-v7a`。从源码构建需准备 JDK 21 或兼容版本、Android SDK 37、NDK 28.2.13676358 和 CMake 3.22.1，并通过 `ANDROID_HOME` 或 `local.properties` 指定 Android SDK。

```sh
./gradlew :anr-trace:testDebugUnitTest :anr-trace:assembleRelease
```

## 版本维护

发布新版本时同步更新模块 build.gradle.kts 的 version、AnrModels.kt 中的 AnrMonitorVersion.VALUE、协议测试和接入示例。保持 Kotlin 包名与 JNI 桥接类名一致。

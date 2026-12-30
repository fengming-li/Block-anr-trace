# anrTrace

[English](README.md) · **简体中文**

Android 主线程卡顿与 ANR 诊断库。anrTrace 在卡顿期间多次采集主线程调用栈，记录当时正在执行的消息。发生 ANR 后，匹配成功的报告共用同一个事件 ID，方便你对照卡顿现场、实时判定依据和系统留存的线程记录。

**Android 8.0+（API 26）** · **arm64-v8a / armeabi-v7a** · **本地 JSON 报告**

[快速接入](#快速接入) · [读取和上报](#读取和上报) · [报告解读](docs/reports.zh-CN.md)

## 核心能力

| 能力 | 能看到什么 |
| --- | --- |
| 主线程卡顿检测 | 默认在单条消息执行达到 300 ms 时开始抓栈，持续卡顿时多次补采。结合消息耗时和线程状态，定位计算、等锁或同步 Binder 调用的位置。 |
| 消息时间线 | 按时间查看慢消息、组件消息、短消息数量和空闲间隔，还原卡顿前后主线程的工作顺序。 |
| 方法耗时估算 | 同一条消息连续采到相同调用栈时，给出首次到末次命中的时间跨度，帮助筛选值得排查的方法。 |
| 消息队列延迟检测 | 用同步消息探测主队列的等待时间。即使单条任务都很短，也能发现大量任务排队造成的响应延迟。 |
| 实时 ANR 检测 | 收到外部 SIGQUIT 后，结合队首超时或系统未响应状态记录判定依据。匹配到同一条消息时，可直接关联已有的卡顿报告。 |
| 历史 ANR 追溯 | Android 11 及以上可在下次启动时读取退出记录。系统保留了 ART trace 时，还能查看其他线程的调用栈。 |
| 线程调度分析 | 在设备允许读取时，查看主线程实际运行和排队等待 CPU 的时间。检测线程严重迟到时，报告会额外记录它的调度数据。 |

## 快速接入

### 1. 引入依赖

在应用模块的 `build.gradle.kts` 中添加依赖。如果项目还没有配置包含该版本的 Maven 仓库，请按下方「从源码接入」的步骤配置本地仓库。

```kotlin
dependencies {
    implementation("com.anr.trace:block-anr-trace:0.9.1")
}
```

<details>
<summary>从源码接入时，如何配置本地 Maven 仓库？</summary>

准备好[构建环境](#从源码构建)后，在 anrTrace 项目根目录运行以下命令，生成的 AAR 和依赖元数据位于 `build/repo/`。

```sh
./gradlew :anr-trace:publishReleasePublicationToLocalRepository
```

假设本仓库目录名为 `Block-anr-trace`，与宿主项目同级，在宿主的 `settings.gradle.kts` 中合并以下仓库配置。目录不同请相应调整路径。

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("../Block-anr-trace/build/repo") }
    }
}
```

也可以运行 `./gradlew :anr-trace:publishToMavenLocal` 并在宿主仓库中加入 `mavenLocal()`。本仓库的示例应用直接依赖源码模块，接入时只需选择一种方式。

</details>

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
    android.util.Log.d("anrTrace", "${event.state} ${event.eventId}")
}
```

在调试页面复现一次超过 300 ms 的主线程阻塞。恢复后，在 Logcat 中搜索 `anrTrace`，记下 `BLOCK` 后的事件 ID。普通卡顿默认合批写入，等待约 5 秒后在应用私有目录 `files/anr_events/` 查看 JSON，用 `events[].eventId` 找到本次事件。

## 读取和上报

anrTrace 将报告保存在本地，上传由宿主应用负责。可在后台任务中使用已有的上传服务，确认成功后删除对应文件。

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

## 从源码构建

准备 JDK 21、Android SDK 37、NDK 28.2.13676358 和 CMake 3.22.1。通过 `ANDROID_HOME` 或 `local.properties` 指定 SDK 目录。

```sh
./gradlew :anr-trace:testDebugUnitTest :anr-trace:assembleRelease
```

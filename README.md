# AnrTrace

AnrTrace 是 Android 主线程卡顿和 ANR 采集库。核心模块为 `:anr-trace`，包含消息时间线、渐进抓栈、栈去重、方法耗时估算、SIGQUIT 监控及历史 ANR 回捞。报告保存在应用私有目录，由宿主选择读取、上报和清理方式。

## 构建

使用 Android Studio 打开本目录。准备 JDK 21 或兼容版本、Android SDK 37、NDK 28.2.13676358、CMake 3.22.1，并通过 ANDROID_HOME 或本机 local.properties 指定 Android SDK。最低支持 API 26，Native 库支持 arm64-v8a 和 armeabi-v7a。

```sh
./gradlew :anr-trace:testDebugUnitTest :anr-trace:assembleRelease
```

## 运行演示 App

`:app` 使用 Jetpack Compose 构建演示页，直接依赖本地的 `:anr-trace`，在 `DemoApplication.onCreate()` 中初始化 `AnrMonitor`。可以在 Android Studio 中运行 `app`，也可以在连接 ARM 设备后执行：

```sh
./gradlew :app:installDebug
adb shell am start -n com.anr.trace.demo/.MainActivity
```

页面提供单条消息阻塞 2 秒、单条消息阻塞 10 秒，以及连续 3 条消息各阻塞 2 秒。每条消息都在主线程独立分发。页面会显示监控回调的事件类型及 ID，可用该 ID 核对 JSON 报告。10 秒场景可用于观察长卡顿，系统 ANR 的确认取决于设备上的实际证据。

另有两个场景用来对照主线程等待时的栈：

- **线程 B 持锁**。后台线程 `demo-lock-owner-B` 拿到锁后持有 6 秒。主线程 A 尝试获取同一把锁，预期可在采样中看到 `BLOCKED` 和 `MainActivity.waitForWorkerLock`。
- **跨进程 Binder 互等**。主线程同步调用 App 私有进程 `:binder_demo` 的服务。服务交给工作线程同步回调客户端，客户端 Binder 线程向主线程投递确认消息并等待。主线程正在等远端返回，确认消息只能排队。6 秒后回调超时返回，主线程恢复。预期主线程栈中可见 `IWaitService$Stub$Proxy.requestClientAck` 和 Binder 事务调用。

阻塞期间可以点击底部的「测试 UI 响应」按钮，观察点击计数何时更新。SDK 采样针对主线程，两端的调用顺序及客户端回调线程可通过 `adb logcat -s AnrTraceDemo` 核对。

**消息洪峰**的两种模式均处理 100 项任务，每项模拟耗时 100 ms，总工作量约 10 秒。

- 「主线程洪峰」一次性投递 100 条独立消息。主线程每处理完一条就交回 Looper，输入有机会在任务之间被处理。
- 「后台处理洪峰」在后台依次完成相同的工作，UI 消费进度时只取最新完成数。

底部按钮的点击回调会更新计数并弹出带有点击序号的 Toast。按钮下方的延迟记录从触摸抬起到按钮收到事件的耗时，触摸回调自身的执行时间另计。

普通卡顿在恢复后按默认的 5 秒窗口合批写入。调试包可用以下命令列出报告：

```sh
adb shell run-as com.anr.trace.demo ls files/anr_events
```

初始化后，`StuckDetector` 的 `anr-detector` 线程默认每 2 秒向主线程投递一条普通同步消息，同时最多一条在途。可用
`AnrMonitorConfig.queueProbeIntervalMs` 和 `queueDelayThresholdMs` 调整间隔及延迟阈值，任一值小于等于 0 即关闭探针。
主线程等待达到默认 5 秒阈值时，StuckDetector 单独采一次主线程栈及消息时间线，异步写入
`Block-Delay-<事件ID>.json`，沿用普通 BLOCK 的采样率和启动配额。持续积压期间，同一条探针只报告一次。
文件的 `reportKind` 为 `BLOCK`，`events[].confirmSource` 为 `QUEUE_DELAY`。顶层 `queueDelay` 记录基于
`SystemClock.uptimeMillis()` 的计划投递时刻和超时检查时刻，`delayMs` 表示检查时已等待的时长。
超时检查时探针仍在排队才采样、落盘并通知监听器一次。主线程回执只负责结束本轮探针并安排下一次投递。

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
    implementation("com.anr.trace:block-anr-trace:0.41.0")
}
```

## 初始化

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

宿主可在后台线程调用 `AnrMonitor.pendingEventFiles()` 获取报告，通过 `AnrMonitor.deleteEventFile(file)` 删除已处理的文件。Android 11 及以上版本可在后续启动时回捞系统留存的历史 ANR 信息。方法耗时来自采样时间差，仅用于估算。

## 版本维护

发布新版本时同步更新模块 build.gradle.kts 的 version、AnrModels.kt 中的 AnrMonitorVersion.VALUE、协议测试和接入示例。保持 Kotlin 包名与 JNI 桥接类名一致。

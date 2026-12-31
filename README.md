# BlockAnrTrace

**English** · [简体中文](README.zh-CN.md)

**What happened before the ANR?**

An Android performance monitoring library for diagnosing main thread stalls and ANRs through progressive stack sampling, message timelines, and CPU scheduling analysis.

By the time Android captures a stack, the main thread may already be back in `nativePollOnce`. BlockAnrTrace samples Java stacks while a message is still running. When the records match, a shared event ID links those samples to the live ANR report and Android's thread dump.

Android 8.0+ (API 26) · arm64-v8a / armeabi-v7a · Local JSON reports · [Apache-2.0](LICENSE)

[Quick start](#quick-start) · [How it works](#how-it-works) · [Read a report](docs/reports.md) · [Collect and upload reports](#collect-and-upload-reports)

## Features

| Feature | What you can learn |
| --- | --- |
| Main thread stall detection | By default, sampling starts when a message has been running for 300 ms. Follow successive stacks and thread states to find expensive work, lock contention, or synchronous Binder calls. |
| Message timeline | Reconstruct the sequence of slow messages, component callbacks, groups of short tasks, and idle periods around a stall. |
| Method duration estimates | See how long the same stack appeared in consecutive samples of one message. Use that span to identify methods worth investigating. |
| Queue delay detection | A hundred 100 ms tasks can delay a tap by 10 seconds. A synchronous probe detects the backlog even when each task finishes below the stall threshold. |
| Live ANR detection | After an external SIGQUIT, BlockAnrTrace checks for an overdue message at the head of the queue or a system-reported unresponsive process. A matching stall report shows what the main thread was doing. |
| Historical ANR traces | On Android 11 and later, BlockAnrTrace reads exit records on the next launch. If Android retained an ART trace, you can inspect other threads too. |
| Thread scheduling | Where available, compare time running on the CPU with time waiting for CPU access. A severely delayed detector callback also records scheduling data for the detector thread. |

## Quick start

### 1. Add the dependency

Once 1.0.0 is available on Maven Central, make sure your project uses `google()` and `mavenCentral()` in `settings.gradle.kts`. Add this dependency to your app module’s `build.gradle.kts`.

```kotlin
dependencies {
    implementation("io.github.fengming-li:block-anr-trace:1.0.0")
}
```

### 2. Start monitoring

Call `AnrMonitor.init(this)` once, early in `Application.onCreate()`.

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

If your app already has an `Application` subclass, add the call there. Otherwise, register the new class with `android:name=".MyApplication"` on the `<application>` element in your manifest. For apps with multiple processes, see how [DemoApplication](app/src/main/kotlin/com/anr/trace/demo/DemoApplication.kt) limits monitoring to the main process.

### 3. Verify your first event

During development, add a listener after initialization to log live stalls and ANRs.

```kotlin
AnrMonitor.addListener { event ->
    android.util.Log.d("BlockAnrTrace", "${event.state} ${event.eventId}")
}
```

Reproduce a main thread stall longer than 300 ms in a debug build. After the app recovers, filter Logcat by `BlockAnrTrace` and copy the ID next to `BLOCK`. By default, BlockAnrTrace batches ordinary stalls for about 5 seconds. Then look for the ID in `events[].eventId` in the JSON files under your app's private `files/anr_events/` directory.

## How it works

### Message timeline and queue delay

A slow message and a backlog of short tasks can both freeze the UI. BlockAnrTrace tracks dispatches through the main Looper and independently posts a synchronous probe to the same queue.

![Looper dispatches feed a rolling timeline. If the probe is still waiting after 5 seconds, the detector captures the main stack, recent history and available pending messages.](docs/images/message-queue.png)

By default, the detector checks the probe after 5 seconds. It captures one `QUEUE_DELAY` snapshot per continuous delay, even if every individual message finishes in under 300 ms.

### From stack samples to key methods

By default, the detector starts sampling the main thread when a message is still running at 300 ms. It schedules the next three samples 150 ms apart, then gradually increases the interval if the same message is still running.

![During an 850 ms message, stack A appears at 300, 450 and 600 ms. Its top frame gets a 300 ms estimate. Stack B appears only once, at 750 ms.](docs/images/stack-sampling.png)

In this example, `decodeImage()` appears at the top of the same full stack three times in a row. The `methodTrace` entry spans **300 ms** from the first hit to the last. It cannot tell whether the method ran continuously or was called repeatedly. A single hit stays in the raw samples without a duration estimate.

## Collect and upload reports

BlockAnrTrace saves reports locally. Your app controls uploads. Run this example in a background worker and return `true` from `upload` only after your service confirms receipt.

```kotlin
import com.anr.trace.AnrMonitor
import java.io.File

fun uploadPendingReports(upload: (File) -> Boolean) {
    for (file in AnrMonitor.pendingEventFiles()) {
        if (upload(file)) AnrMonitor.deleteEventFile(file)
    }
}
```

A listener can run before the file is ready. Historical ANR reports also arrive asynchronously after startup. Check for pending reports periodically and keep network calls out of the listener. On startup, BlockAnrTrace cleans up reports older than 7 days.

## Configuration

To change the defaults, replace the initialization call in `Application.onCreate()` with the following.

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

This starts stack sampling at 500 ms, keeps the 5-second queue probe, and samples 20% of ordinary stall reports. The default rate is 100%. ANRs and stall reports saved separately upon ANR confirmation bypass this sampling rate.

See [AnrMonitorConfig](anr-trace/src/main/kotlin/com/anr/trace/AnrMonitorConfig.kt) for all options.

## Reporting issues

[Open an issue](https://github.com/fengming-li/Block-anr-trace/issues/new) with your BlockAnrTrace version, Android API level, device model, and steps to reproduce. For missed samples, include the message duration and sample timestamps. Remove personal data, tokens, and private app details from any excerpts.

## License

BlockAnrTrace is licensed under the [Apache License, Version 2.0](LICENSE).

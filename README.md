# anrTrace

**English** · [简体中文](README.zh-CN.md)

anrTrace helps you diagnose main thread stalls and Application Not Responding (ANR) errors on Android. It samples the main thread's Java stack during a stall and records which message the thread is handling. When reports match, a shared event ID connects those samples to the ANR detection evidence and the thread dump Android saved.

**Android 8.0+ (API 26)** · **arm64-v8a / armeabi-v7a** · **Local JSON reports**

[Quick start](#quick-start) · [Collect and upload reports](#collect-and-upload-reports) · [Read a report](docs/reports.md)

## Features

| Feature | What you can learn |
| --- | --- |
| Main thread stall detection | By default, sampling starts when a message has been running for 300 ms. Follow successive stacks and thread states to find expensive work, lock contention, or synchronous Binder calls. |
| Message timeline | Reconstruct the sequence of slow messages, component callbacks, groups of short tasks, and idle periods around a stall. |
| Method duration estimates | See how long the same stack appeared in consecutive samples of one message. Use that span to identify methods worth investigating. |
| Queue delay detection | A synchronous probe measures how long a message waits in the main queue. It can reveal a backlog even when every task is short. |
| Live ANR detection | After an external SIGQUIT, anrTrace checks for an overdue message at the head of the queue or a system-reported unresponsive process. A matching stall report shows what the main thread was doing. |
| Historical ANR traces | On Android 11 and later, anrTrace reads exit records on the next launch. If Android retained an ART trace, you can inspect other threads too. |
| Thread scheduling | Where available, compare time running on the CPU with time waiting for CPU access. A severely delayed detector callback also records scheduling data for the detector thread. |

## Quick start

### 1. Add the dependency

Add the following to your app module's `build.gradle.kts`. If your repositories don't already serve this version, follow the local Maven instructions below.

```kotlin
dependencies {
    implementation("com.anr.trace:block-anr-trace:0.9.1")
}
```

<details>
<summary>Building from source? Set up a local Maven repository</summary>

Set up the [build tools](#build-from-source), then run the following from the root of this repository. Gradle writes the AAR and dependency metadata to `build/repo/`.

```sh
./gradlew :anr-trace:publishReleasePublicationToLocalRepository
```

Merge the following into your app project's `settings.gradle.kts`. The example assumes that `Block-anr-trace` and your app project are sibling directories. Adjust the path to match your checkout.

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("../Block-anr-trace/build/repo") }
    }
}
```

Alternatively, run `./gradlew :anr-trace:publishToMavenLocal` and add `mavenLocal()` to your app's repositories. The demo in this repository uses a direct module dependency. Choose one source for the SDK.

</details>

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
    android.util.Log.d("anrTrace", "${event.state} ${event.eventId}")
}
```

Reproduce a main thread stall longer than 300 ms in a debug build. After the app recovers, filter Logcat by `anrTrace` and copy the ID next to `BLOCK`. By default, anrTrace batches ordinary stalls for about 5 seconds. Then look for the ID in `events[].eventId` in the JSON files under your app's private `files/anr_events/` directory.

## Collect and upload reports

anrTrace saves reports locally. Your app controls uploads. Run this example in a background worker and return `true` from `upload` only after your service confirms receipt.

```kotlin
import com.anr.trace.AnrMonitor
import java.io.File

fun uploadPendingReports(upload: (File) -> Boolean) {
    for (file in AnrMonitor.pendingEventFiles()) {
        if (upload(file)) AnrMonitor.deleteEventFile(file)
    }
}
```

A listener can run before the file is ready. Historical ANR reports also arrive asynchronously after startup. Check for pending reports periodically and keep network calls out of the listener. On startup, anrTrace cleans up reports older than 7 days.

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

## Build from source

Use JDK 21, Android SDK 37, NDK 28.2.13676358, and CMake 3.22.1. Set the SDK path in `ANDROID_HOME` or `local.properties`.

```sh
./gradlew :anr-trace:testDebugUnitTest :anr-trace:assembleRelease
```

# Reading a BlockAnrTrace report

**English** · [简体中文](reports.zh-CN.md) · [Back to README](../README.md)

Start with the event ID. Search for it in `events[].eventId`. Several stalls can share a file, and even a batch with one event uses the batch ID in its filename.

## Choose the right report

| Report | How to identify it | Where to look first |
| --- | --- | --- |
| Batched stalls | `reportKind = BLOCK` with `batchId` | Top-level `messages`, `samples`, `stackTable`, and `methodTraces` |
| Standalone stall | `reportKind = BLOCK` without `batchId` | Messages, samples, and stacks inside `snapshots[]` |
| Queue delay | Standalone `BLOCK` with a top-level `queueDelay` | Probe wait time and the number of short messages in the snapshot |
| Live ANR | `reportKind = ANR` | `events[].confirmSource` and `systemAnrInfo` when available |
| Historical ANR | `reportKind = ANR_EXIT` | `exitInfo`, `trace.status`, and `trace.text` |

The `meta` object records the process name, collection channel, Android API level, and SDK version. Group reports by the host app's `buildType`, `versionName`, and numeric `versionCode`. The app's debuggable flag determines the build type. Historical reports recover build details from the matching live event. Missing build details use `unknown` for strings and `0` for the version code.

## A message stalled for 2 seconds. Where is its stack?

For a batch of ordinary stalls, follow these steps.

1. Find the event in `events[]` and copy its `messageId`. This ID links messages to samples within one monitoring session. Use `eventId` across reports.
2. Find that message in `messages[]`. Add `wallDuration` to `startUptime` to get the end of the dispatch. On the timeline, `WINDOW` groups short messages and `IDLE` marks a gap between dispatches.
3. Filter `samples[]` by `boundMessageId`. Check that each `captureUptime` falls within the dispatch. A stack captured after the message ended may belong to a later task.
4. For each sample, find the entry with the same `stackId` in the batch's `stackTable[]` and read its `frames`. If the stack starts in Binder, follow it down to the calling app code. For a `BLOCKED` thread, a historical trace may identify the lock owner. For `WAITING` or `TIMED_WAITING`, look for calls such as `wait` and `await`.

When the device exposes scheduling counters, subtract successive `schedRunning` and `schedRunnableWait` readings to get the nanoseconds the main thread spent running and waiting for CPU access, respectively.

The first sample's message appears in `currentMessages[]` for a batch or `snapshots[].currentMessage` for a standalone stall. When a completed dispatch matches both the message ID and start time, BlockAnrTrace updates `elapsed` with its `wallDuration`. Otherwise it uses the estimate from later samples, or the initial value if there were no follow-up samples.

### Why does the method account for only 1.3 seconds?

Suppose the first sample lands 300 ms into the message and every sample through 1,600 ms shows the same full stack. The span in `methodTraces[].methodTrace[].duration` is 1,300 ms. The estimate excludes time before the first sample, gaps between different stacks, and time after the last sample.

With only one sample, `methodTrace` can be empty. You can still look up the raw stack by `stackId`. Consecutive matches show that the same call path appeared at several points. They can also come from repeated calls to the same method.

## Why did a tap wait if every message was short?

In the top-level `queueDelay` object, subtract `scheduledUptime` from `observedUptime` to see how many milliseconds the probe had already waited at the time of the check. Inspect each `WINDOW` entry's `count` and `wallDuration` alongside `pendingQueue`, when available, to look for a backlog.

The demo label `BLOCK · QUEUE_DELAY` corresponds to `snapshots[].reason = QUEUE_DELAY`. The event's `confirmSource` is `NONE`. By default, the probe checks every 5 seconds and reports a continuous delay only once. Set `queueDelayThresholdMs` to 0 to disable it.

## How do I connect a stall to an ANR?

1. **Check the detection evidence.** After an external SIGQUIT, BlockAnrTrace checks whether the head of the main queue is overdue or the system reports the process as `NOT_RESPONDING`. The live report's `confirmSource` identifies which check triggered it. Read `systemAnrInfo.shortMsg` and `systemAnrInfo.longMsg` when available.
2. **Find the stall.** Search the `events[]` of existing `BLOCK` reports for the same `eventId`. A match is possible even if BlockAnrTrace wrote the batch before the signal arrived. A live ANR report can also exist without matching main thread samples.
3. **Check the system trace.** On Android 11 and later, BlockAnrTrace reads `ApplicationExitInfo` on a subsequent launch. When `associationStatus = MATCHED_ART_TIME`, the process name, PID, and trace timestamp uniquely matched a live event. Both reports share an `eventId`. The historical report keeps a separate `exitId` for deduplication.

Check `trace.status` before reading `trace.text`. A trace may be complete (`COMPLETE`), truncated (`TRUNCATED`), unavailable (`UNAVAILABLE`), or unreadable (`ERROR`). The process exited at `exitInfo.timestamp`. The historical report's `createdWallTime` records when BlockAnrTrace collected it. If the process recovered from an ANR and later exited for another reason, a matched report includes that reason in `exitInfo.subsequentExitReason`.

## Why did a long stall produce only one sample?

Calculate `timeoutEnteredUptime - timeoutDueUptime` for the sample. This tells you how many milliseconds late the detector callback was. Then compare `captureUptime` with the end of the dispatch to see whether the sample missed the stall.

When a scheduled check runs at least 5 seconds late and is associated with a stall, `events[].detectorScheduling` records the latest such observation.

| Field | Meaning |
| --- | --- |
| `lateMs` | Callback delay in milliseconds, excluding time spent collecting the stack |
| `observedUptime - baselineUptime` | Scheduling observation window in milliseconds, which can be longer than the stall |
| `deltaSchedRunningNs`, `deltaSchedRunnableWaitNs` | Nanoseconds the detector thread spent running and waiting for CPU access during that window |
| `mainThreadDeltaSchedRunningNs`, `mainThreadDeltaSchedRunnableWaitNs` | Corresponding main thread times in the same window. Divide by 1,000,000 for milliseconds. |
| `detectorNice`, `detectorCgroup`, `detectorCpusAllowed` | Detector thread's nice value, control group, and allowed CPUs at collection time |
| `baselineHistory` | Up to three recent normal baseline readings. Compare adjacent cumulative counters to inspect earlier intervals. |

The first check establishes a baseline. Normal checks refresh it at most once every 10 seconds. A check that is at least 5 seconds late also resets the baseline while preserving the previous normal readings. Missing or invalid counters cause BlockAnrTrace to omit the corresponding differences.

For example, 44 ms waiting for CPU access over a 21-second window explains little of a 16-second callback delay. The remaining time can include normal sleep or blocking. Check system logs or a scheduling trace before concluding that the process was frozen.

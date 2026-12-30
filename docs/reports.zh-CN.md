# 如何读懂一份 BlockAnrTrace 报告

[English](reports.md) · **简体中文** · [返回 README](../README.zh-CN.md)

拿到事件 ID 后，先在 `events[].eventId` 中查找它。多次普通卡顿可能共用一个文件。即使批次里只有一个事件，文件名中的 ID 也是批次 ID。

## 先找对报告

| 报告 | 识别方式 | 优先查看 |
| --- | --- | --- |
| 普通卡顿批次 | `reportKind = BLOCK`，有 `batchId` | 顶层的 `messages`、`samples`、`stackTable` 和 `methodTraces` |
| 单独保存的卡顿 | `reportKind = BLOCK`，无 `batchId` | `snapshots[]` 内的消息、样本和调用栈 |
| 队列延迟 | 单独保存的 `BLOCK`，有顶层 `queueDelay` | 探针排队时长和快照里的短消息数量 |
| 实时 ANR | `reportKind = ANR` | `events[].confirmSource` 和可用的 `systemAnrInfo` |
| 历史 ANR | `reportKind = ANR_EXIT` | `exitInfo`、`trace.status` 和 `trace.text` |

`meta` 记录进程名、采集通道、Android API 级别和 SDK 版本。按宿主版本分组时使用 `buildType`、`versionName` 和数字字段 `versionCode`。构建类型按宿主可调试标记区分。历史报告从匹配的实时记录恢复构建信息，未知时使用 `unknown` 和版本号 `0`。

## 一条消息卡了 2 秒，如何找到对应的栈？

以普通卡顿批次为例。

1. 在 `events[]` 中找到目标事件，记下 `messageId`。同一会话中可以用它匹配消息和采样，跨报告关联优先使用 `eventId`。
2. 在 `messages[]` 中找到相同的消息 ID。将 `startUptime` 加上 `wallDuration`，得到消息执行结束时间。时间线中的 `WINDOW` 汇总短消息，`IDLE` 表示两次分发之间的间隔。
3. 筛选 `samples[].boundMessageId` 对应的样本，按 `captureUptime` 检查采样是否落在消息执行期间。若采样晚于消息结束，栈可能已经切换到后续任务。
4. 用每条样本的 `stackId` 查同一批次中 `stackTable[].frames`。例如栈顶停在 Binder 调用时，向下找业务调用方。若线程状态为 `BLOCKED`，可结合历史线程记录查找持锁者。遇到 `WAITING` 或 `TIMED_WAITING`，可检查栈中的 `wait`、`await` 等调用。

设备支持时，可比较相邻样本中 `schedRunning` 和 `schedRunnableWait` 的差值，分别得到主线程实际运行和就绪等待 CPU 的纳秒数。

首采现场保留在 `currentMessages[]`，单事件报告对应 `snapshots[].currentMessage`。能匹配同一消息 ID 和开始时间的结束记录时，SDK 用 `wallDuration` 校正 `elapsed`。否则使用补采估值，未补采时保留首采值。

### 为什么消息耗时 2 秒，方法只显示 1.3 秒？

假设主线程在第 300 ms 首次被采样，到第 1600 ms 都连续命中同一完整调用栈。此时 `methodTraces[].methodTrace[].duration` 为 1300 ms。首次采样之前、切换调用栈之间以及末次采样之后的时间不会分配给这个方法。

只有一个样本时，`methodTrace` 可以为空，原始栈仍可通过 `stackId` 查看。连续命中只说明多个采样点出现了相同调用路径，同一方法也可能被反复调用。

## 没有单条慢消息，为什么点击仍会延迟？

查看顶层 `queueDelay`。用 `observedUptime - scheduledUptime` 得到检测时探针已经等待的毫秒数。再看快照中各个 `WINDOW` 的 `count`、`wallDuration` 和可用的 `pendingQueue`，判断队列前面是否堆积了很多短任务。

示例应用显示的 `BLOCK · QUEUE_DELAY` 对应 `snapshots[].reason = QUEUE_DELAY`。它的 `events[].confirmSource` 为 `NONE`。默认探针每 5 秒检查一次，持续超时只记录一次，将 `queueDelayThresholdMs` 设为 0 可关闭。

## 如何把卡顿和 ANR 关联起来？

1. **看判定依据。** 收到外部 SIGQUIT 后，SDK 会检查主队列队首是否超时，或当前进程是否处于 `NOT_RESPONDING` 状态。实时报告里的 `confirmSource` 标明判定来源。有系统摘要时，查看 `systemAnrInfo.shortMsg` 和 `longMsg`。
2. **找卡顿现场。** 在已有的 `BLOCK` 报告的 `events[]` 中查找相同的 `eventId`。如果卡顿在信号到达前已写入批次，仍可通过事件 ID 关联。仅有实时 ANR 报告时，可能缺少对应的主线程采样。
3. **补查系统记录。** Android 11 及以上，后续启动时从 `ApplicationExitInfo` 读取历史信息。若 `associationStatus = MATCHED_ART_TIME`，说明系统 trace 的进程、PID 和时间唯一匹配到一次实时事件。此时共用 `eventId`，并保留独立的 `exitId` 用于去重。

`trace.status` 为 `COMPLETE` 或 `TRUNCATED` 时可查看完整或截断的原文。`UNAVAILABLE` 表示未取得原文，`ERROR` 表示读取失败。系统退出时间看 `exitInfo.timestamp`，历史文件的 `createdWallTime` 表示采集时间。若进程从 ANR 恢复后因其他原因退出，匹配成功时 `exitInfo.subsequentExitReason` 会记录实际退出原因。

## 卡了很久，为什么只有一次采样？

先看样本中的 `timeoutEnteredUptime - timeoutDueUptime`。它表示检测回调迟到的毫秒数。再比较 `captureUptime` 与消息结束时间，判断是否错过了卡顿现场。

检测回调迟到至少 5 秒并关联到卡顿事件时，`events[].detectorScheduling` 会记录最近一次迟到观测。

| 字段 | 含义 |
| --- | --- |
| `lateMs` | 实际进入回调比计划晚了多久，不含本轮抓栈耗时 |
| `observedUptime - baselineUptime` | 调度统计窗口，单位为毫秒，可能比卡顿持续时间更长 |
| `deltaSchedRunningNs`、`deltaSchedRunnableWaitNs` | 窗口内检测线程运行、就绪等待 CPU 的时间，单位为纳秒 |
| `mainThreadDeltaSchedRunningNs`、`mainThreadDeltaSchedRunnableWaitNs` | 同一窗口内主线程的两项增量，除以 1,000,000 可换算为毫秒 |
| `detectorNice`、`detectorCgroup`、`detectorCpusAllowed` | 采集时检测线程的nice 值、控制组和允许使用的 CPU |
| `baselineHistory` | 最近 3 次正常基线，记录两个线程的累计计数，可比较相邻读数的差值 |

检测线程首次检查时建立基线，此后每隔至少 10 秒在正常检查中刷新一次。严重迟到也会刷新增量起点，保留此前的正常基线。缺少有效计数时会省略相应增量。

例如，21 秒的统计窗口内只等待了 44 ms 的 CPU，单凭这一项很难解释 16 秒的检测迟到。其余时间可能包含正常休眠或阻塞。要确认进程冻结，仍需对照系统日志或调度轨迹。

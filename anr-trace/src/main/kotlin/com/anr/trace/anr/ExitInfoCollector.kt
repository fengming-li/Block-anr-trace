package com.anr.trace.anr

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.EventMeta
import com.anr.trace.report.AnrEventStorage
import com.anr.trace.report.AnrExitLinks
import com.anr.trace.report.EventStorageQueue
import com.anr.trace.utils.AnrLog
import com.anr.trace.utils.ProcessNameProvider

/** 初始化后异步回捞系统保留的 ANR 原文，包括 ANR 恢复后因其他原因退出的进程。 */
internal class ExitInfoCollector(
    private val context: Context,
    private val config: AnrMonitorConfig,
    private val storage: AnrEventStorage,
    private val queue: EventStorageQueue,
) {
    fun start() {
        if (!config.exitInfoEnabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        queue.submit {
            if (queue.closed) return@submit
            try {
                enqueueExits()
            } catch (error: Exception) {
                AnrLog.v("exit info collection failed: ${error.javaClass.simpleName}")
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun enqueueExits() {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val processName = ProcessNameProvider.current(context)
        val deadline = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        val links = storage.historicalAnrLinks(processName)
        val signalPids = AnrExitLinks.signalPids(links)
        var remaining = config.maxHistoricalAnrs.coerceIn(1, 64)
        val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 64)
            .asSequence()
            .takeWhile { remaining > 0 }
            .filter { it.processName == processName && it.timestamp >= deadline }
            // Native 崩溃的流可能是二进制 tombstone。其他退出只检查已有实时 ANR 的 PID。
            .filter { it.reason == ApplicationExitInfo.REASON_ANR ||
                (it.reason != ApplicationExitInfo.REASON_CRASH_NATIVE && it.pid in signalPids) }

        // 逐条打开流，未匹配的普通退出不占用历史 ANR 配额。
        queue.submitHistory(exits.iterator()) { exit ->
            runCatching {
                if (collectOne(processName, exit, links)) remaining--
            }.onFailure { AnrLog.v("exit info save failed: ${it.javaClass.simpleName}") }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun collectOne(processName: String, exit: ApplicationExitInfo, links: Set<String>): Boolean {
        val exitId = HistoricalAnrIdentity.of(processName, exit.pid, exit.timestamp, exit.reason)
        if (storage.isHistoricalAnrHandled(processName, exitId)) return false
        val trace = HistoricalTraceReader.read(config.maxExitTraceBytes, cancelled = { queue.closed }) {
            exit.traceInputStream
        }
        if (queue.closed || Thread.currentThread().isInterrupted) return false
        val report = HistoricalAnrReport(
            exitId, processName, System.currentTimeMillis(), SystemClock.uptimeMillis(),
            HistoricalExitDetails(
                pid = exit.pid,
                timestamp = exit.timestamp,
                importance = exit.importance,
                pssKb = exit.pss,
                subsequentExitReason = exit.reason.takeUnless { it == ApplicationExitInfo.REASON_ANR },
            ),
            trace,
            meta = EventMeta(channel = "EXIT_INFO", androidSdk = Build.VERSION.SDK_INT),
        )
        val resolved = AnrExitLinks.resolveForCollection(report, links)
        AnrLog.v(
            "exitInfo pid=${exit.pid} reason=${exit.reason} trace=${trace.status} " +
                "association=${resolved?.associationStatus ?: "SKIPPED"}",
        )
        return resolved != null && storage.saveHistoricalAnr(resolved)
    }
}

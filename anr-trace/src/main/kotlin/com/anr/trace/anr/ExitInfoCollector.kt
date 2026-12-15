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
import com.anr.trace.report.EventStorageQueue
import com.anr.trace.utils.AnrLog
import com.anr.trace.utils.ProcessNameProvider

/** 系统接口只提供历史退出信息；初始化后后台读取一次，不在当前 SIGQUIT 上假装拿到当前 trace。 */
//read;获取历史的退出信息，应用启动后后台读取一次。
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
        val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 64)
            .filter { it.reason == ApplicationExitInfo.REASON_ANR && it.processName == processName && it.timestamp >= deadline }
            // 先排除已完成记录，再应用本次配额，否则最新一批会永久挡住更早的未处理记录。
            .filterNot { storage.isHistoricalAnrHandled(processName,
                HistoricalAnrIdentity.of(processName, it.pid, it.timestamp, it.reason)) }
            .take(config.maxHistoricalAnrs.coerceIn(1, 64))
        // 只排入退出记录，轮到该项时再打开 trace，避免同时持有多份大文本。
        queue.submitHistory(exits.iterator()) { exit ->
            runCatching { collectOne(processName, exit) }
                .onFailure { AnrLog.v("exit info save failed: ${it.javaClass.simpleName}") }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun collectOne(processName: String, exit: ApplicationExitInfo) {
        val exitId = HistoricalAnrIdentity.of(processName, exit.pid, exit.timestamp, exit.reason)
        if (storage.isHistoricalAnrHandled(processName, exitId)) return
        val trace = HistoricalTraceReader.read(config.maxExitTraceBytes, cancelled = { queue.closed }) {
            exit.traceInputStream
        }
        if (queue.closed || Thread.currentThread().isInterrupted) return
        val report = HistoricalAnrReport(
            exitId, processName, System.currentTimeMillis(), SystemClock.uptimeMillis(),
            // reason 仅用于筛选和生成稳定的 exitId，不再重复写入退出信息。
            HistoricalExitDetails(
                pid = exit.pid,
                timestamp = exit.timestamp,
                importance = exit.importance,
                pssKb = exit.pss,
            ),
            trace,
            meta = EventMeta(channel = "EXIT_INFO", androidSdk = Build.VERSION.SDK_INT),
        )
        storage.saveHistoricalAnr(report)
    }
}

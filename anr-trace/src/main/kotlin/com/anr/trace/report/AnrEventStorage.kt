package com.anr.trace.report

import android.annotation.SuppressLint
import android.content.Context
import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.anr.ExitInfoCollector
import com.anr.trace.anr.HistoricalAnrIdentity
import com.anr.trace.anr.HistoricalAnrReport
import com.anr.trace.utils.AnrLog
import com.anr.trace.utils.ProcessNameProvider
import java.io.File

/**
 * 信号线程直接保存实时 ANR，历史回捞和 BLOCK 共用存储线程。
 * BLOCK 只提交给 [BlockEventStorage]，避免检测线程等待文件写入或 ANR 索引更新。
 */
internal class AnrEventStorage(
    private val context: Context,
    private val config: AnrMonitorConfig,
) {

    private companion object {
        const val PREF_NAME = "anr_monitor"
        const val MAX_HANDLED_EXITS = 64
        const val DIR_NAME = "anr_events"
        const val FILE_SUFFIX = ".json"
    }

    private val prefs by lazy {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    // Android SharedPreferences 不支持多进程并发写同一个文件，索引按进程使用独立文件。
    private val linkPrefs by lazy {
        val processKey = HistoricalAnrIdentity.of(ProcessNameProvider.current(context), 0, 0, 0)
        context.getSharedPreferences("anr_links_$processKey", Context.MODE_PRIVATE)
    }

    private val eventDir: File by lazy {
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }
    }

    private val queue = EventStorageQueue()
    private val blocks = BlockEventStorage(config, queue, directory = { eventDir })

    // ---- ANR 报告保存 ----

    /** 当前 ANR 独立即时落盘；补充系统摘要时只替换自身文件，不反复冲刷普通 BLOCK 批次。 */
    @Synchronized
    fun saveCurrentAnr(event: AnrEvent): Boolean {
        return !queue.closed && runCatching {
            val file = CurrentAnrReportWriter.write(eventDir, event)
            if (config.exitInfoEnabled) rememberAnrLink(event)
            AnrLog.v("current ANR saved: ${file.name}, info=${event.systemAnrInfo?.status}")
            true
        }.getOrElse {
            AnrLog.v("current ANR save failed: ${it.javaClass.simpleName}")
            false
        }
    }

    // ---- 启动时回捞历史 ANR ----

    fun enqueueHistoricalAnrs() = ExitInfoCollector(context, config, this, queue).start()

    fun isHistoricalAnrHandled(processName: String, exitId: String): Boolean = runCatching {
        prefs.getStringSet(historicalKey(processName), emptySet())?.contains(exitId) == true
    }.getOrDefault(false)

    // 历史文件及去重记录只由存储线程写入，避免大文件写入期间持有实时 ANR 的锁。
    fun saveHistoricalAnr(report: HistoricalAnrReport): Boolean {
        return !queue.closed && runCatching {
            HistoricalReportWriter.write(eventDir, associateHistoricalReport(report))
            // 只有原文已确定且写入成功，才能跳过下次启动的回捞。
            if (report.trace.isFinal) markExitHandled(report)
            true
        }.getOrElse {
            AnrLog.v("historical ANR save failed: ${it.javaClass.simpleName}")
            false
        }
    }

    // ---- 跨启动关联与历史退出去重 ----

    @SuppressLint("UseKtx")
    private fun rememberAnrLink(event: AnrEvent) {
        // 报告已经保存，关联索引失败不能中断本次上报。
        runCatching {
            val key = linkKey(event.processName)
            val records = linkPrefs.getStringSet(key, emptySet()).orEmpty()
            val updated = AnrExitLinks.remember(records, event)
            if (updated != records && !linkPrefs.edit().putStringSet(key, updated).commit()) {
                AnrLog.v("ANR association checkpoint failed")
            }
        }.onFailure { AnrLog.v("ANR association failed: ${it.javaClass.simpleName}") }
    }

    private fun associateHistoricalReport(report: HistoricalAnrReport): HistoricalAnrReport = runCatching {
        // 关联失败时沿用退出记录自身的 ID，仍可独立保存系统原文。
        val records = linkPrefs.getStringSet(linkKey(report.processName), emptySet()).orEmpty()
        AnrExitLinks.associate(report, records)
    }.getOrDefault(report)

    @SuppressLint("UseKtx")
    private fun markExitHandled(report: HistoricalAnrReport) {
        val key = historicalKey(report.processName)
        val ids = prefs.getStringSet(key, emptySet()).orEmpty().toMutableSet()
        // 系统退出历史最多查询 64 项，持久化去重也保持有界。
        if (ids.size >= MAX_HANDLED_EXITS && report.exitId !in ids) ids.remove(ids.first())
        ids.add(report.exitId)
        if (!prefs.edit().putStringSet(key, ids).commit()) {
            AnrLog.v("exit info checkpoint failed")
        }
    }

    private fun linkKey(processName: String): String =
        "signal_links_${HistoricalAnrIdentity.of(processName, 0, 0, 0)}"

    private fun historicalKey(processName: String): String =
        "handled_exit_ids_${HistoricalAnrIdentity.of(processName, 0, 0, 0)}"

    // ---- BLOCK 异步入队，返回值只表示是否接受任务 ----

    fun enqueueOrdinaryBlock(event: AnrEvent): Boolean = blocks.enqueueOrdinary(event)

    fun enqueueImmediateBlock(event: AnrEvent): Boolean = blocks.enqueueImmediate(event)

    // ---- 本地文件管理 ----

    /** 读取待上报事件文件，交由上层上报后调用 [delete] 清理。 */
    fun pendingFiles(): List<File> = runCatching {
        eventDir.listFiles { file -> file.isFile && file.name.endsWith(FILE_SUFFIX) }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()
    }.getOrElse { emptyList() }

    fun delete(file: File) {
        runCatching { file.delete() }
    }

    /** 清理过期文件，避免长期占用磁盘。 */
    fun cleanExpired(maxAgeMillis: Long) {
        val deadline = System.currentTimeMillis() - maxAgeMillis
        runCatching {
            eventDir.listFiles()?.forEach { file ->
                if (file.lastModified() < deadline) file.delete()
            }
        }
    }

    /** 停止接受事件，已接受的写入和最后一批 flush 仍在存储线程按序完成。 */
    @Synchronized
    fun close() {
        queue.close(blocks::flushOnClose)
    }
}

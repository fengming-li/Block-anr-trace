package com.anr.trace.timeline

import android.annotation.SuppressLint
import android.os.Looper
import android.os.SystemClock
import android.util.Printer
import com.anr.trace.utils.AnrLog

/**
 * 主线程消息采集器。通过 Looper Printer 获取消息开始/结束边界。
 *
 * Printer 传入的原始字符串直接交给时间线保存，不解析 target、what 或 callback。
 * 每个边界只读取 uptime；主线程 CPU 时间由 [MainThreadTimeline] 在实际生成记录时滚动采样。
 */
internal class LooperCollector(
    private val timeline: MainThreadTimeline,
) {

    private companion object {
        const val CHANNEL_NONE = "NONE"
        const val CHANNEL_PRINTER = "PRINTER"
    }

    @Volatile
    var channelName: String = CHANNEL_NONE
        private set

    /** 保存原有 Printer 并转发，避免覆盖其他组件已设置的日志监听。 */
    private var originalPrinter: Printer? = null

    private var printerInstalled = false

    fun install() {
        if (channelName != CHANNEL_NONE) return
        printerInstalled = installPrinterChannel()
        if (!printerInstalled) {
            AnrLog.v("install failed, no channel available")
            return
        }
        channelName = CHANNEL_PRINTER
        AnrLog.v("installed channel=$channelName")
    }

    private fun installPrinterChannel(): Boolean = runCatching {
        val mainLooper = Looper.getMainLooper()
        originalPrinter = readExistingPrinter(mainLooper)
        mainLooper.setMessageLogging(TimelinePrinter())
        true
    }.getOrElse { error ->
        AnrLog.v("printer channel unavailable: ${error.javaClass.simpleName}")
        false
    }

    /** 读取已有 Printer 以便转发，避免覆盖其他组件的日志监听功能。 */
    @SuppressLint("DiscouragedPrivateApi")
    private fun readExistingPrinter(looper: Looper): Printer? = runCatching {
        val field = Looper::class.java.getDeclaredField("mLogging")
        field.isAccessible = true
        field.get(looper) as? Printer
    }.getOrNull()

    private inner class TimelinePrinter : Printer {
        override fun println(x: String?) {
            originalPrinter?.println(x)
            if (x == null) return
            when {
                DispatchLogBoundary.isStart(x) -> timeline.onDispatchStart(
                    msg = x,
                    startUptime = SystemClock.uptimeMillis(),
                )

                DispatchLogBoundary.isEnd(x) -> timeline.onDispatchEnd(
                    endUptime = SystemClock.uptimeMillis(),
                )
            }
        }
    }

    fun uninstall() {
        if (printerInstalled) {
            runCatching { Looper.getMainLooper().setMessageLogging(originalPrinter) }
            printerInstalled = false
        }
        channelName = CHANNEL_NONE
    }
}

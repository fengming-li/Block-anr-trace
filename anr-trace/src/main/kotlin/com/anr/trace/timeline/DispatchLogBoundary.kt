package com.anr.trace.timeline

import com.anr.trace.MessageEvent

/**
 * 只识别 Looper Printer 的开始/结束边界。
 *
 * 这里刻意不解析 target、callback 或 what：原始 println 内容由 [MainThreadTimeline]
 * 直接保存到 [MessageEvent.msg]，避免消息热路径和落盘模型依赖系统字符串格式细节。
 */
internal object DispatchLogBoundary {

    private const val PREFIX_START = ">>>>> Dispatching to "
    private const val PREFIX_END = "<<<<< Finished to "

    fun isStart(log: String): Boolean = log.startsWith(PREFIX_START)

    fun isEnd(log: String): Boolean = log.startsWith(PREFIX_END)
}

package com.anr.trace.timeline

/**
 * 识别 Looper Printer 中由 ActivityThread.H 分发的应用组件消息。
 *
 * 组件消息必须在结束前就完成分类，否则短消息会被并入 WINDOW，结束后再解析已无法拆分。
 * 因此这里运行在每条消息开始的主线程热路径：只比较 target 前缀并从末尾扫描 what，
 * 不创建 substring，也不解析 callback。
 *
 * what 值来自 AOSP ActivityThread.H：
 * - API 27 及更早的 Activity 生命周期使用 100..109、112、125、126；
 * - API 28 起 Activity 生命周期合并为 EXECUTE_TRANSACTION=159，重建为 160；
 * - Receiver、Service、Provider 消息码跨版本保持稳定。
 */
internal object ComponentMessageResolver {

    private const val DISPATCH_PREFIX = ">>>>> Dispatching to "
    private const val ACTIVITY_THREAD_H = "android.app.ActivityThread\$H"
    private const val DIRECT_TARGET = DISPATCH_PREFIX + ACTIVITY_THREAD_H
    private const val WRAPPED_TARGET = DISPATCH_PREFIX + "Handler (" + ACTIVITY_THREAD_H + ")"

    fun isComponentDispatch(log: String): Boolean {
        if (!hasActivityThreadTarget(log)) return false
        val what = parseTrailingWhat(log) ?: return false
        return isComponentWhat(what)
    }

    private fun hasActivityThreadTarget(log: String): Boolean =
        hasTargetPrefix(log, DIRECT_TARGET) || hasTargetPrefix(log, WRAPPED_TARGET)

    private fun hasTargetPrefix(log: String, targetPrefix: String): Boolean {
        if (!log.startsWith(targetPrefix)) return false
        val boundaryIndex = targetPrefix.length
        return boundaryIndex == log.length || log[boundaryIndex].isWhitespace() ||
            log[boundaryIndex] == '{'
    }

    /** 从最后一个 `: ` 后手动解析 what，避免在每条消息上创建临时字符串。 */
    private fun parseTrailingWhat(log: String): Int? {
        val separator = log.lastIndexOf(": ")
        if (separator < 0) return null

        var index = separator + 2
        while (index < log.length && log[index].isWhitespace()) index++
        if (index == log.length) return null

        var value = 0
        var digitCount = 0
        while (index < log.length) {
            val char = log[index]
            if (char !in '0'..'9') break
            val digit = char - '0'
            if (value > (Int.MAX_VALUE - digit) / 10) return null
            value = value * 10 + digit
            digitCount++
            index++
        }
        if (digitCount == 0) return null
        while (index < log.length && log[index].isWhitespace()) index++
        return value.takeIf { index == log.length }
    }

    private fun isComponentWhat(what: Int): Boolean = when (what) {
        // API 27 及更早的 Activity 生命周期与回调。
        in 100..109,
        112, // NEW_INTENT
        125, // ACTIVITY_CONFIGURATION_CHANGED
        126, // RELAUNCH_ACTIVITY (legacy)

        // BroadcastReceiver。
        113, // RECEIVER

        // Service 生命周期。
        114, // CREATE_SERVICE
        115, // SERVICE_ARGS
        116, // STOP_SERVICE
        121, // BIND_SERVICE
        122, // UNBIND_SERVICE

        // ContentProvider.onCreate。
        145, // INSTALL_PROVIDER

        // API 28+ Activity ClientTransaction。
        159, // EXECUTE_TRANSACTION
        160, // RELAUNCH_ACTIVITY
        -> true

        else -> false
    }
}

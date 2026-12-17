package com.anr.trace.stack

internal object StackTraceFrames {
    /** 保留运行时返回的全部帧，避免裁掉调用根后无法分析深层调用路径。 */
    fun toSnapshotStack(stackTrace: Array<StackTraceElement>): List<String> =
        stackTrace.map { frame -> "at $frame" }
}

package com.anr.trace.stack

import org.junit.Assert.assertEquals
import org.junit.Test

class StackTraceFramesTest {

    @Test
    fun `keeps all frames of a short stack`() {
        val stack = arrayOf(
            StackTraceElement("java.lang.Thread", "sleep", null, -2),
            StackTraceElement("MainWork", "run", "MainWork.kt", 42),
            StackTraceElement("Caller", "call", null, -1),
        )

        assertEquals(listOf(
            "at java.lang.Thread.sleep(Native Method)",
            "at MainWork.run(MainWork.kt:42)",
            "at Caller.call(Unknown Source)",
        ), StackTraceFrames.toSnapshotStack(stack))
    }

    @Test
    fun `keeps all frames at the previous 150 frame boundary`() {
        val stack = stackTrace(150)

        assertEquals(
            stack.map { "at $it" },
            StackTraceFrames.toSnapshotStack(stack),
        )
    }

    @Test
    fun `keeps all deep frames beyond the old limit while preserving order`() {
        // 深调用根必须保留，不能只把旧上限改大后仍默默裁剪。
        val stack = stackTrace(2_000)

        val result = StackTraceFrames.toSnapshotStack(stack)

        assertEquals(stack.size, result.size)
        assertEquals(stack.map { "at $it" }, result)
    }

    private fun stackTrace(size: Int): Array<StackTraceElement> =
        Array(size) { index ->
            StackTraceElement("Class$index", "method$index", "File.kt", index + 1)
        }
}

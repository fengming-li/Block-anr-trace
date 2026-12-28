package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorVersion
import com.anr.trace.AnrSnapshot
import com.anr.trace.AnrState
import com.anr.trace.BuildConfig
import com.anr.trace.ConfirmSource
import com.anr.trace.CurrentMessage
import com.anr.trace.EventMeta
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType
import com.anr.trace.SnapshotReason
import com.anr.trace.ThreadSnapshot
import com.anr.trace.asReport
import com.anr.trace.stack.withSamples
import com.anr.trace.utils.toJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 落盘协议与本地可读格式应反映简化后的消息结构。 */
class MessageEventProtocolTest {

    @Test
    fun `report library version matches the SDK build`() {
        assertEquals(BuildConfig.ANR_TRACE_VERSION, EventMeta().libVersion)
    }

    @Test
    fun `formatter prints raw msg and cpu wall durations`() {
        val snapshot = AnrSnapshot(
            reason = SnapshotReason.BLOCK_SUSPECT,
            captureUptime = 2_000L,
            captureWallTime = 3_000L,
            messages = listOf(
                MessageEvent(
                    seq = 0L,
                    type = MessageEventType.SLOW,
                    startUptime = 1_000L,
                    messageId = 7L,
                    count = 1,
                    cpuDuration = 80L,
                    wallDuration = 300L,
                    msg = ">>>>> Dispatching raw: 114",
                )
            ),
        )

        val formatted = SnapshotFormatter.format(snapshot)
        assertTrue(formatted.contains("msgId=7 count=1"))
        assertTrue(formatted.contains("cpu=80ms wall=300ms"))
        assertFalse(formatted.contains("messageWall="))
        assertTrue(formatted.contains("msg=>>>>> Dispatching raw: 114"))
        assertFalse(formatted.contains("target="))
        assertFalse(formatted.contains("what="))
    }

    @Test
    fun `formatter prints idle type and duration`() {
        val snapshot = AnrSnapshot(
            reason = SnapshotReason.BLOCK_SUSPECT,
            captureUptime = 2_000L,
            captureWallTime = 3_000L,
            messages = listOf(
                MessageEvent(
                    seq = 0L,
                    type = MessageEventType.IDLE,
                    startUptime = 1_000L,
                    wallDuration = 100L,
                )
            ),
        )

        val formatted = SnapshotFormatter.format(snapshot)
        assertTrue(formatted.contains("IDLE"))
        assertTrue(formatted.contains("count=0 wall=100ms"))
    }

    @Test
    fun `formatter prints one at prefix for current and legacy stack frames`() {
        val frames = listOf("at java.lang.Thread.sleep(Native Method)", "MainWork.run(MainWork.kt:42)")
        val snapshot = AnrSnapshot(SnapshotReason.BLOCK_SUSPECT, 100L, 200L)
            .withSamples(listOf(ThreadSnapshot(1, "main", "TIMED_WAITING", stack = frames)))

        val lines = SnapshotFormatter.format(snapshot).lineSequence().filter { it.startsWith("    ") }.toList()
        assertEquals(listOf("    at java.lang.Thread.sleep(Native Method)", "    at MainWork.run(MainWork.kt:42)"), lines)
    }

    @Test
    fun `serialized message event uses only simplified fields`() {
        val json = MessageEvent(
            seq = 1L,
            type = MessageEventType.SLOW,
            startUptime = 2L,
            messageId = 3L,
            count = 1,
            cpuDuration = 4L,
            wallDuration = 5L,
            msg = "raw-printer-message",
        ).toJson()

        listOf(
            "\"seq\"",
            "\"type\"",
            "\"startUptime\"",
            "\"messageId\"",
            "\"count\"",
            "\"cpuDuration\"",
            "\"wallDuration\"",
            "\"msg\"",
        ).forEach { field -> assertTrue("missing $field in $json", json.contains(field)) }
        listOf(
            "\"messageDuration\"",
            "\"componentName\"",
            "\"what\"",
            "\"targetClass\"",
            "\"callbackClass\"",
            "\"wait\"",
            "\"work\"",
        )
            .forEach { field -> assertFalse("unexpected $field in $json", json.contains(field)) }
    }

    @Test
    fun `serialized snapshot no longer contains resource gauges or check times`() {
        val json = AnrSnapshot(
            reason = SnapshotReason.BLOCK_SUSPECT,
            captureUptime = 1L,
            captureWallTime = 2L,
        ).toJson()

        assertFalse(json.contains("\"resources\""))
        assertFalse(json.contains("\"checkTimes\""))
        assertTrue(json.contains("\"messages\""))
        assertTrue(json.contains("\"pendingQueue\""))
        assertFalse(json.contains("\"threads\""))
    }

    @Test
    fun `event payloads omit check times while retaining snapshot evidence`() {
        AnrState.entries.forEach { state ->
            val snapshot = AnrSnapshot(
                reason = if (state == AnrState.ANR) {
                    SnapshotReason.ANR
                } else {
                    SnapshotReason.BLOCK_SUSPECT
                },
                captureUptime = 1L,
                captureWallTime = 2L,
                currentMessage = CurrentMessage(0L, 1L, "work", 7L),
            ).withSamples(listOf(ThreadSnapshot(tid = 123, name = "main", javaState = "RUNNABLE")))
            val json = AnrEvent(
                eventId = "event",
                processName = "test.app",
                state = state,
                confirmSource = ConfirmSource.NONE,
                snapshots = listOf(snapshot),
            ).asReport().toJson()

            val expectedState = if (state == AnrState.ANR) "ANR" else "BLOCK"
            val expectedReason = if (state == AnrState.ANR) "ANR" else "BLOCK_SUSPECT"
            assertTrue(json.contains("\"reportKind\":\"$expectedState\""))
            assertTrue(json.contains("\"reason\":\"$expectedReason\""))
            assertFalse(json.contains("\"checkTimes\""))
            val meta = com.google.gson.JsonParser.parseString(json).asJsonObject.getAsJsonObject("meta")
            assertEquals(AnrMonitorVersion.VALUE, meta["libVersion"].asString)
            assertEquals(setOf("libVersion", "channel", "androidSdk", "buildType", "versionName", "versionCode", "processName"), meta.keySet())
            assertTrue(json.contains("\"currentMessage\""))
            assertTrue(json.contains("\"messageId\":7"))
            assertFalse(json.contains("\"threads\""))
            assertTrue(json.contains("\"stackTable\""))
            assertTrue(json.contains("\"samples\""))
        }
    }
}

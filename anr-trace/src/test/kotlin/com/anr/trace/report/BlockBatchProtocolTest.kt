package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.AnrMonitorVersion
import com.anr.trace.AnrSnapshot
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.anr.trace.CurrentMessage
import com.anr.trace.DetectorScheduling
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType
import com.anr.trace.SnapshotReason
import com.anr.trace.ThreadSnapshot
import com.anr.trace.asReport
import com.anr.trace.block.StuckDetector
import com.anr.trace.stack.BlockStackBuffer
import com.anr.trace.stack.resolveThreads
import com.anr.trace.stack.withSamples
import com.anr.trace.utils.fromLocalJson
import com.anr.trace.utils.toJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingBlockBatchTest {

    private val first = AnrEvent(
        eventId = "first",
        processName = "test",
        state = AnrState.BLOCK,
        confirmSource = ConfirmSource.NONE,
    )
    private val second = first.copy(eventId = "second")

    @Test
    fun `only first event requests a fixed batch timer`() {
        val batch = PendingBlockBatch()

        assertTrue(batch.add(first))
        assertFalse(batch.add(second))
        assertEquals(2, batch.size)
    }

    @Test
    fun `drain preserves order and next event starts a new window`() {
        val batch = PendingBlockBatch()
        batch.add(first)
        batch.add(second)

        assertEquals(listOf(first, second), batch.drain())
        assertEquals(0, batch.size)
        assertTrue(batch.add(first))
    }
}

class BlockBatchProtocolTest {

    @Test
    fun `batch json carries progressed then completed current message duration instead of first sample elapsed`() {
        val initial = AnrSnapshot(
            SnapshotReason.BLOCK_SUSPECT, captureUptime = 1_301L, captureWallTime = 10_301L,
            currentMessage = CurrentMessage(1_000L, 301L, "running", 42L),
        )
        val samples = BlockStackBuffer().apply {
            add(stack(42L, "same-stack").copy(captureUptime = 1_301L))
        }
        val state = StuckDetector.SuspectState("test", 42L, initial, samples)
        state.addSupplementalSample(stack(42L, "same-stack").copy(captureUptime = 2_800L), 0L, 0L)
        val unfinished = state.finish(null)
        val completed = state.finish(listOf(
            MessageEvent(1L, MessageEventType.SLOW, 1_000L, messageId = 42L, wallDuration = 2_000L),
        ))
        for ((snapshot, elapsed) in listOf(unfinished to 1_800L, completed to 2_000L)) {
            val event = event(emptyList(), emptyList()).copy(messageId = 42L, snapshots = listOf(snapshot))
            val batch = BlockBatchBuilder.build("progress", 99_000L, listOf(event), -1L)
            val json = com.google.gson.JsonParser.parseString(batch.toJson()).asJsonObject
            val current = json.getAsJsonArray("currentMessages").single().asJsonObject
            assertEquals(elapsed, current.get("elapsed").asLong)
            assertEquals(1_000L, current.get("startUptime").asLong)
            assertEquals(42L, current.get("messageId").asLong)
            assertEquals(listOf(1_301L, 2_800L), batch.samples.map { it.captureUptime })
        }
        assertEquals(301L, initial.currentMessage?.elapsed)
    }

    @Test
    fun `detector scheduling belongs to the affected event even without a stack`() {
        val scheduling = DetectorScheduling(
            lateMs = 6000L, baselineUptime = 800L, observedUptime = 7004L,
            deltaSchedRunningNs = 120L, deltaSchedRunnableWaitNs = 4000L,
            mainThreadDeltaSchedRunningNs = 300L, mainThreadDeltaSchedRunnableWaitNs = 2500L,
        )
        val block = event(emptyList(), emptyList()).copy(detectorScheduling = scheduling)
        val normal = block.copy(eventId = "normal", detectorScheduling = null)
        val batch = BlockBatchBuilder.build("batch", 12_000L, listOf(block, normal), -1L)
        val events = com.google.gson.JsonParser.parseString(batch.toJson()).asJsonObject.getAsJsonArray("events")
        val data = events[0].asJsonObject.getAsJsonObject("detectorScheduling")
        assertEquals(4000L, data.get("deltaSchedRunnableWaitNs").asLong)
        assertEquals(120L, data.get("deltaSchedRunningNs").asLong)
        assertEquals(300L, data.get("mainThreadDeltaSchedRunningNs").asLong)
        assertEquals(2500L, data.get("mainThreadDeltaSchedRunnableWaitNs").asLong)
        assertEquals(6000L, data.get("lateMs").asLong)
        assertFalse(data.has("detectorNice"))
        assertFalse(data.has("detectorCgroup"))
        assertFalse(data.has("detectorCpusAllowed"))
        assertEquals(scheduling, data.toString().fromLocalJson<DetectorScheduling>())
        assertFalse(events[1].asJsonObject.has("detectorScheduling"))
        assertEquals(scheduling, block.asReport().events.single().detectorScheduling)
    }

    @Test
    fun `batch json preserves independent capture times for repeated stacks`() {
        val first = stack(42L, "same-stack").copy(captureUptime = 1_000L, captureWallTime = 10_000L,
            timeoutDueUptime = 700L, timeoutEnteredUptime = 990L)
        val second = first.copy(captureUptime = 1_300L, captureWallTime = 10_300L,
            timeoutDueUptime = 1_150L, timeoutEnteredUptime = 1_151L)
        val batch = BlockBatchBuilder.build(
            batchId = "timed-batch",
            createdWallTime = 99_000L,
            events = listOf(event(emptyList(), listOf(first, second))),
            afterMessageSeqExclusive = -1L,
        )

        val json = com.google.gson.JsonParser.parseString(batch.toJson()).asJsonObject
        val stacks = json.getAsJsonArray("samples").map { it.asJsonObject }

        assertEquals(listOf(1_000L, 1_300L), stacks.map { it.get("captureUptime").asLong })
        assertEquals(listOf(10_000L, 10_300L), stacks.map { it.get("captureWallTime").asLong })
        assertEquals(listOf(42L, 42L), stacks.map { it.get("boundMessageId").asLong })
        assertEquals(listOf(700L, 1_150L), stacks.map { it.get("timeoutDueUptime").asLong })
        assertEquals(listOf(990L, 1_151L), stacks.map { it.get("timeoutEnteredUptime").asLong })
        assertEquals(99_000L, json.get("createdWallTime").asLong)
        assertEquals(listOf(first, second), batch.resolveThreads())
    }

    @Test
    fun `unknown stack time is not filled from snapshot or batch time`() {
        val unknown = stack(42L, "legacy-stack")
        val batch = BlockBatchBuilder.build("legacy", 99_000L,
            listOf(event(emptyList(), listOf(unknown))), -1L)

        assertNull(batch.resolveThreads().single().captureUptime)
        assertNull(batch.resolveThreads().single().captureWallTime)
        val sample = com.google.gson.JsonParser.parseString(batch.toJson()).asJsonObject
            .getAsJsonArray("samples")[0].asJsonObject
        assertFalse(sample.has("timeoutDueUptime"))
        assertFalse(sample.has("timeoutEnteredUptime"))
    }

    @Test
    fun `default ordinary block batch window is five seconds`() {
        assertEquals(5_000L, AnrMonitorConfig().blockBatchWindowMs)
    }

    @Test
    fun `builder creates one batch with merged messages and ordered stacks`() {
        val firstMessage = message(seq = 1L, messageId = 41L, wallDuration = 100L, msg = "first")
        val pendingMessage = message(seq = 2L, messageId = 42L, wallDuration = 100L, msg = "pending")
        val completedMessage = pendingMessage.copy(wallDuration = 300L, msg = "completed")
        val lastMessage = message(seq = 3L, messageId = 43L, wallDuration = 100L, msg = "last")
        val firstStack = stack(boundMessageId = 42L, frame = "first-stack")
        val repeatedStack = stack(boundMessageId = 42L, frame = "first-stack")
        val secondStack = stack(boundMessageId = 43L, frame = "second-stack")
        val first = event(
            messages = listOf(firstMessage, pendingMessage),
            stacks = listOf(firstStack, repeatedStack),
        )
        val second = event(
            messages = listOf(completedMessage, lastMessage),
            stacks = listOf(secondStack),
        )

        val batch = BlockBatchBuilder.build(
            batchId = "batch-id",
            createdWallTime = 1_000L,
            events = listOf(first, second),
            afterMessageSeqExclusive = -1L,
        )

        assertEquals("test", batch.processName)
        assertEquals(listOf(1L, 2L, 3L), batch.messages.map { it.seq })
        assertEquals(completedMessage, batch.messages.first { it.seq == 2L })
        assertEquals(listOf(42L, 43L), batch.currentMessages.map { it.messageId })
        assertEquals(listOf("current-42", "current-43"), batch.currentMessages.map { it.msg })
        assertEquals(listOf(firstStack, repeatedStack, secondStack), batch.resolveThreads())
        assertEquals(listOf(42L, 42L, 43L), batch.resolveThreads().map { it.boundMessageId })
        // Builder 只读取输入，仍可能交给 listener 的原事件保持不变。
        assertEquals(listOf(firstMessage, pendingMessage), first.snapshots.single().messages)
        assertEquals(listOf(firstStack, repeatedStack), first.snapshots.single().resolveThreads())
    }

    @Test
    fun `next batch only keeps messages after successfully persisted seq`() {
        val cursor = PersistedMessageSeqCursor()
        val firstBatch = BlockBatchBuilder.build(
            batchId = "first",
            createdWallTime = 1_000L,
            events = listOf(
                event(
                    messages = listOf(
                        message(0L, 40L, 100L, "zero"),
                        message(1L, 41L, 100L, "one"),
                    ),
                    stacks = listOf(stack(41L, "first-stack")),
                ),
            ),
            afterMessageSeqExclusive = cursor.lastPersistedSeq,
        )
        cursor.onWriteResult(firstBatch.messages, saved = true)

        val secondBatch = BlockBatchBuilder.build(
            batchId = "second",
            createdWallTime = 6_000L,
            events = listOf(
                event(
                    messages = listOf(
                        message(0L, 40L, 100L, "zero"),
                        message(1L, 41L, 100L, "one"),
                        message(2L, 42L, 100L, "two"),
                    ),
                    stacks = listOf(stack(42L, "second-stack")),
                ),
            ),
            afterMessageSeqExclusive = cursor.lastPersistedSeq,
        )

        assertEquals(1L, cursor.lastPersistedSeq)
        assertEquals(listOf(2L), secondBatch.messages.map { it.seq })
        assertEquals(listOf(42L), secondBatch.currentMessages.map { it.messageId })
        assertEquals(listOf(42L), secondBatch.resolveThreads().map { it.boundMessageId })
    }

    @Test
    fun `failed write does not advance persisted message seq`() {
        val cursor = PersistedMessageSeqCursor()
        val batch = BlockBatchBuilder.build(
            batchId = "failed",
            createdWallTime = 1_000L,
            events = listOf(
                event(
                    messages = listOf(message(0L, 40L, 100L, "zero")),
                    stacks = emptyList(),
                ),
            ),
            afterMessageSeqExclusive = cursor.lastPersistedSeq,
        )

        cursor.onWriteResult(batch.messages, saved = false)

        assertEquals(-1L, cursor.lastPersistedSeq)
    }

    @Test
    fun `pending window does not advance cursor before completed version`() {
        val cursor = PersistedMessageSeqCursor()
        val pending = MessageEvent(
            seq = 0L,
            type = MessageEventType.WINDOW,
            startUptime = 100L,
            messageId = 0L,
            count = 2,
            cpuDuration = -1L,
            wallDuration = 100L,
        )
        val pendingBatch = BlockBatchBuilder.build(
            batchId = "pending",
            createdWallTime = 1_000L,
            events = listOf(event(listOf(pending), emptyList())),
            afterMessageSeqExclusive = cursor.lastPersistedSeq,
        )
        cursor.onWriteResult(pendingBatch.messages, saved = true)

        val completed = pending.copy(messageId = -1L, cpuDuration = 20L, wallDuration = 300L)
        val completedBatch = BlockBatchBuilder.build(
            batchId = "completed",
            createdWallTime = 6_000L,
            events = listOf(event(listOf(completed), emptyList())),
            afterMessageSeqExclusive = cursor.lastPersistedSeq,
        )

        assertTrue(pendingBatch.messages.isEmpty())
        assertEquals(-1L, cursor.lastPersistedSeq)
        assertEquals(listOf(completed), completedBatch.messages)
    }

    @Test
    fun `serialized batch shares payload across lightweight event descriptors`() {
        val shared = message(
            seq = 7L,
            messageId = 42L,
            wallDuration = 300L,
            msg = "shared-raw-message",
        )
        val batch = BlockBatchBuilder.build(
            batchId = "batch-id",
            createdWallTime = 1_000L,
            events = listOf(
                event(listOf(shared), listOf(stack(42L, "stack-a"))),
                event(listOf(shared), listOf(stack(42L, "stack-b"))),
            ),
            afterMessageSeqExclusive = -1L,
        )

        val json = batch.toJson()

        assertTrue(json.contains("\"batchId\":\"batch-id\""))
        assertTrue(json.contains("\"libVersion\":\"${AnrMonitorVersion.VALUE}\""))
        assertFalse(json.contains("\"protocolVersion\""))
        assertEquals(1, json.split("shared-raw-message").size - 1)
        assertTrue(json.contains("\"messages\""))
        assertTrue(json.contains("\"currentMessages\""))
        assertTrue(json.contains("\"samples\""))
        assertTrue(json.contains("\"stackTable\""))
        assertFalse(json.contains("\"stacks\""))
        val events = com.google.gson.JsonParser.parseString(json).asJsonObject.getAsJsonArray("events")
        assertEquals(2, events.size())
        assertTrue(events.all { it.asJsonObject.get("messageId").asLong == 42L })
        assertFalse(json.contains("\"snapshots\""))
        assertFalse(json.contains("\"messageSeqsByEvent\""))
    }

    private fun event(
        messages: List<MessageEvent>,
        stacks: List<ThreadSnapshot>,
    ): AnrEvent {
        val messageId = stacks.firstOrNull { it.boundMessageId != 0L }?.boundMessageId ?: 0L
        return AnrEvent(
            eventId = "event-$messageId",
            messageId = messageId,
            processName = "test",
            state = AnrState.BLOCK,
            confirmSource = ConfirmSource.NONE,
            snapshots = listOf(
                AnrSnapshot(
                    reason = SnapshotReason.BLOCK_SUSPECT,
                    captureUptime = 1_000L,
                    captureWallTime = 2_000L,
                    currentMessage = if (messageId == 0L) null else CurrentMessage(
                        startUptime = 900L,
                        elapsed = 100L,
                        msg = "current-$messageId",
                        messageId = messageId,
                    ),
                    messages = messages,
                ).withSamples(stacks),
            ),
        )
    }

    private fun message(
        seq: Long,
        messageId: Long,
        wallDuration: Long,
        msg: String,
    ): MessageEvent = MessageEvent(
        seq = seq,
        type = MessageEventType.SLOW,
        startUptime = 100L,
        messageId = messageId,
        count = 1,
        wallDuration = wallDuration,
        msg = msg,
    )

    private fun stack(boundMessageId: Long, frame: String): ThreadSnapshot = ThreadSnapshot(
        tid = 1,
        name = "main",
        javaState = "RUNNABLE",
        stack = listOf(frame),
        boundMessageId = boundMessageId,
    )
}

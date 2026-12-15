package com.anr.trace.stack

import com.anr.trace.AnrEvent
import com.anr.trace.AnrSnapshot
import com.anr.trace.AnrState
import com.anr.trace.BlockBatch
import com.anr.trace.ConfirmSource
import com.anr.trace.MessageEvent
import com.anr.trace.MessageEventType
import com.anr.trace.SnapshotReason
import com.anr.trace.ThreadSnapshot
import com.anr.trace.block.BlockSnapshotMerger
import com.anr.trace.report.BlockBatchBuilder
import com.anr.trace.utils.fromLocalJson
import com.anr.trace.utils.toJson
import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

internal fun AnrSnapshot.withSamples(samples: List<ThreadSnapshot>): AnrSnapshot =
    BlockStackBuffer().apply { samples.forEach(::add) }.snapshot(this)

internal fun BlockMethodTrace.indices(): IntRange = firstSample until firstSample + sampleCount

class BlockStackSamplesTest {
    @Test
    fun `deep runtime stack survives conversion dictionary json and method analysis without truncation`() {
        val frames = Array(2_000) { index ->
            StackTraceElement("Class$index", "method$index", "File.kt", index + 1)
        }
        val converted = StackTraceFrames.toSnapshotStack(frames)
        val snapshot = base().withSamples(listOf(
            thread(100, *converted.toTypedArray()),
            thread(450, *converted.toTypedArray()),
        ))
        val enriched = BlockMethodTraceAnalyzer.enrich(event(snapshot)).snapshots.single()
        val restored = Gson().fromJson(enriched.toJson(), AnrSnapshot::class.java)
        assertEquals(frames.map { it.toString() }, restored.stackTable.single().frames)
        assertEquals(2, restored.samples.size)
        val trace = restored.methodTraces.single()
        assertEquals(1, trace.methodTrace.size)
        assertTrue(trace.methodTrace.all { it.duration == 350L && it.sampleCount == 2 })
        assertTrue(trace.methodTrace.all { it.firstSample == 0 && it.lastSample == 1 })
        assertEquals(frames.first().toString(), trace.methodTrace.single().frame)
        val json = JsonParser.parseString(enriched.toJson()).asJsonObject
        assertFalse(json.getAsJsonArray("stackTable")[0].asJsonObject.has("truncated"))
        val rawJson = JsonParser.parseString(thread(0, *converted.toTypedArray()).toJson()).asJsonObject
        assertFalse(rawJson.has("stackTruncated"))
    }

    @Test
    fun `repeated stacks retain one immutable frame list and all changing observations`() {
        val source = arrayListOf("java.lang.Thread.sleep(Native Method)", "Worker.run(Worker.kt:42)")
        val buffer = BlockStackBuffer()
        val original = (0..29).map { i ->
            thread(i * 173L, *source.toTypedArray()).copy(
                javaState = if (i % 2 == 0) "TIMED_WAITING" else "RUNNABLE",
                procState = if (i % 2 == 0) "S" else "R",
                schedRunning = i * 3L,
                schedRunnableWait = i * 4L,
            )
        }
        original.forEach(buffer::add)
        val snapshot = buffer.snapshot(base())
        assertFalse(JsonParser.parseString(snapshot.toJson()).asJsonObject.has("threads"))
        assertEquals(1, snapshot.stackTable.size)
        assertEquals(30, snapshot.samples.size)
        assertEquals(original, snapshot.resolveThreads())
        assertTrue(snapshot.samples.all { it.stackId == 1 })
        val resolved = snapshot.resolveThreads()
        assertSame(resolved[0].stack, resolved[29].stack)
        val json = JsonParser.parseString(snapshot.toJson()).asJsonObject
        assertEquals(30, json.getAsJsonArray("samples").size())
        assertFalse(json.getAsJsonArray("samples")[0].asJsonObject.has("stack"))
        assertEquals(1, snapshot.toJson().split("java.lang.Thread.sleep(Native Method)").size - 1)
    }

    @Test
    fun `raw threads and block reports retain per-sample metadata without legacy counters`() {
        val threads = listOf(300L, 450L).map { time ->
            thread(time, "sleep").copy(procState = "S", schedRunning = 123L, schedRunnableWait = 456L)
        }
        val fields = setOf("javaState", "procState", "schedRunning", "schedRunnableWait",
            "boundMessageId", "captureUptime", "captureWallTime")
        val snapshot = base().withSamples(threads)
        val batch = BlockBatchBuilder.build("batch", 10_000L, listOf(event(snapshot)), -1L)
        threads.forEach { thread ->
            val raw = JsonParser.parseString(thread.toJson()).asJsonObject
            assertEquals(fields + setOf("tid", "name", "stack"), raw.keySet())
        }
        for (json in listOf(snapshot.toJson(), batch.toJson())) {
            val samples = JsonParser.parseString(json).asJsonObject.getAsJsonArray("samples")
            assertEquals(threads.size, samples.size())
            samples.forEachIndexed { index, element ->
                val sample = element.asJsonObject
                assertEquals(fields + "stackId", sample.keySet())
                sample.addProperty("name", "main")
                sample.addProperty("tid", 7)
                listOf("utime", "stime", "schedSwitchCount").forEach { sample.addProperty(it, 42) }
                assertEquals(snapshot.samples[index], sample.toString().fromLocalJson<StackSample>())
            }
        }
    }

    @Test
    fun `block and batch replay preserve samples without inferring ids from windows`() {
        val threads = listOf(thread(100, "A"), thread(200, "A"),
            thread(300, "A").copy(tid = 8), thread(400, "A").copy(tid = 8))
        val block = BlockMethodTraceAnalyzer.enrich(event(base().withSamples(threads)))
        val restored = requireNotNull(block.toJson().fromLocalJson<AnrEvent>())
        val snapshot = restored.snapshots.single()
        val persisted = threads.map { it.copy(tid = 0) }
        assertEquals(persisted, snapshot.resolveThreads())
        assertEquals(listOf(7, 8), snapshot.methodTraces.map { it.threadId })
        assertEquals(listOf(100L, 100L), snapshot.methodTraces.map { it.sampleDuration })
        val inMemory = block.snapshots.single()
        assertEquals(threads, inMemory.resolveThreads())
        assertEquals(block, BlockMethodTraceAnalyzer.enrich(block))
        val batch = BlockBatchBuilder.build("batch", 1000L, listOf(block, block), -1L)
        assertEquals(threads + threads, batch.resolveThreads())
        val replay = requireNotNull(batch.toJson().fromLocalJson<BlockBatch>())
        assertEquals(persisted + persisted, replay.resolveThreads())
        assertEquals(listOf(7, 8, 7, 8), replay.methodTraces.map { it.threadId })
    }

    @Test
    fun `neither replay nor writing fills missing thread ids from method windows`() {
        val original = event(base().withSamples(listOf(thread(100, "A"), thread(250, "A"))))
        val block = BlockMethodTraceAnalyzer.enrich(original)
        val replay = requireNotNull(block.toJson().fromLocalJson<AnrEvent>())
        val snapshot = replay.snapshots.single()
        assertEquals(listOf(0, 0), snapshot.resolveThreads().map { it.tid })
        assertTrue(snapshot.samples.all { it.tid == 0 })

        // 写入端不能用旧窗口推断缺失的线程 ID，否则旧分析结果会影响新的分析。
        val single = BlockMethodTraceAnalyzer.enrich(replay).snapshots.single()
        assertSame(snapshot.samples, single.samples)
        assertTrue(single.methodTraces.isEmpty())
        val batch = BlockBatchBuilder.build("batch", 1000L, listOf(replay), -1L)
        assertEquals(snapshot.samples, batch.samples)
        assertTrue(batch.methodTraces.isEmpty())
    }

    @Test
    fun `legacy sample indexes do not override explicit or missing sample ids`() {
        val threads = listOf(thread(100, "A"), thread(200, "A").copy(tid = 8))
        val original = BlockMethodTraceAnalyzer.enrich(event(base().withSamples(threads)))
        val json = JsonParser.parseString(original.toJson()).asJsonObject
        val snapshot = json.getAsJsonArray("snapshots")[0].asJsonObject
        snapshot.getAsJsonArray("methodTraces").forEachIndexed { index, element ->
            val trace = element.asJsonObject
            trace.remove("firstSample")
            trace.remove("sampleCount")
            trace.add("sampleIndexes", JsonParser.parseString("[$index]"))
        }
        snapshot.getAsJsonArray("samples")[0].asJsonObject.addProperty("tid", 123)
        val restored = requireNotNull(json.toString().fromLocalJson<AnrEvent>())
        val replay = restored.snapshots.single()
        assertEquals(listOf(threads[0].copy(tid = 123), threads[1].copy(tid = 0)), replay.resolveThreads())
        assertEquals(listOf(7, 8), replay.methodTraces.map { it.threadId })
    }

    @Test
    fun `legacy raw snapshot is readable through SDK and rewritten without threads`() {
        val main = thread(300, "A")
        val worker = thread(301, "B").copy(tid = 8, name = "worker", boundMessageId = 0)
        val json = """{"reason":"BLOCK_SUSPECT","captureUptime":300,"captureWallTime":1300,
            "threads":[${main.toJson()},${worker.toJson()}]}"""
        for (ignoreNull in listOf(true, false)) {
            val snapshot = requireNotNull(json.fromLocalJson<AnrSnapshot>(ignoreNull))
            assertEquals(listOf(main, worker), snapshot.resolveThreads())
            assertEquals(2, snapshot.stackTable.size)
            assertFalse(JsonParser.parseString(snapshot.toJson()).asJsonObject.has("threads"))
        }
    }

    @Test
    fun `legacy nested snapshot with empty dictionary still restores raw threads`() {
        val main = thread(300, "A")
        val json = """{"eventId":"old","state":"BLOCK","snapshots":[{"reason":"BLOCK_SUSPECT",
            "captureUptime":300,"captureWallTime":1300,"threads":[${main.toJson()}],
            "stackEncoding":null,"stackTable":[],"samples":[]}]}"""
        for (ignoreNull in listOf(true, false)) {
            val snapshot = requireNotNull(json.fromLocalJson<AnrEvent>(ignoreNull)).snapshots.single()
            assertEquals(listOf(main), snapshot.resolveThreads())
        }
    }

    @Test
    fun `encoded snapshot uses dictionary even if an obsolete threads array remains`() {
        val sample = thread(300, "A")
        val snapshot = BlockMethodTraceAnalyzer.enrich(event(base().withSamples(listOf(sample))))
        val json = JsonParser.parseString(snapshot.toJson()).asJsonObject
        json.getAsJsonArray("snapshots")[0].asJsonObject.add("threads", JsonParser.parseString("[]"))
        val restored = requireNotNull(json.toString().fromLocalJson<AnrEvent>())
        assertEquals(listOf(sample.copy(tid = 0)), restored.snapshots.single().resolveThreads())
    }

    @Test
    fun `hash collisions require full equality and order and line stay distinct`() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val buffer = BlockStackBuffer()
        listOf(
            thread(0, "Aa"), thread(10, "BB"), thread(20, "Aa"),
            thread(30, "A", "B"), thread(40, "B", "A"),
            thread(50, "Work.run(Work.kt:1)"), thread(60, "Work.run(Work.kt:2)"),
            thread(70, "Aa"),
        ).forEach(buffer::add)
        assertEquals(listOf(1, 2, 1, 3, 4, 5, 6, 1), buffer.samples().map { it.stackId })
    }

    @Test
    fun `capture list changes and later buffer writes cannot mutate handed off snapshot`() {
        val frames = arrayListOf("B", "A")
        val buffer = BlockStackBuffer()
        buffer.add(thread(0).copy(stack = frames))
        val handedOff = buffer.snapshot(base())
        frames[0] = "C"
        buffer.add(thread(20, "D", "A"))
        assertEquals(listOf("B", "A"), handedOff.stackTable.single().frames)
        assertEquals(1, handedOff.samples.size)
        assertEquals(2, buffer.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (handedOff.stackTable.single().frames as MutableList<String>).add("changed")
        }
    }

    @Test
    fun `A B A reuses dictionary without joining method occurrences or losing actual timing`() {
        val raw = listOf(
            thread(0, "sleep", "run"), thread(150, "sleep", "run"),
            thread(350, "calculate", "run"), thread(600, "sleep", "run"),
        )
        val encoded = base().withSamples(raw)
        assertEquals(listOf(1, 1, 2, 1), encoded.samples.map { it.stackId })
        val actual = BlockMethodTraceAnalyzer.enrich(event(encoded)).snapshots.single().methodTraces
        assertEquals(BlockMethodTraceAnalyzer.analyze(encoded.stackTable, encoded.samples), actual)
        val sleeps = actual.single().methodTrace.filter { it.frame == "sleep" }
        assertEquals(listOf(150L), sleeps.map { it.duration })
        assertEquals(listOf(2), sleeps.map { it.sampleCount })
        assertEquals(listOf(1), sleeps.map { it.lastSample })
        assertEquals(raw, encoded.resolveThreads())
    }

    @Test
    fun `dictionary round trip preserves unknown times and empty stack boundaries`() {
        val raw = listOf(
            thread(0, "A"), thread(10, "A").copy(captureUptime = null, captureWallTime = null),
            thread(20, "A"), thread(30), thread(40, "A"),
        )
        val encoded = BlockMethodTraceAnalyzer.enrich(event(base().withSamples(raw))).snapshots.single()
        val replay = Gson().fromJson(encoded.toJson(), AnrSnapshot::class.java)
        assertEquals(raw.map { it.copy(tid = 0) }, replay.resolveThreads())
        val windows = replay.methodTraces
        assertEquals(encoded.methodTraces, windows)
        assertEquals(listOf(listOf(0), listOf(2), listOf(4)), windows.map { it.indices().toList() })
        assertTrue(windows.all { it.sampleDuration == 0L })
    }

    @Test
    fun `different dictionaries remap ids and preserve event windows even for same message`() {
        val first = base().withSamples(listOf(thread(0, "A"), thread(150, "B")))
        val second = base().withSamples(listOf(thread(200, "B"), thread(600, "A")))
        val events = listOf(event(first), event(second))
        assertEquals(listOf(1, 2), second.samples.map { it.stackId })
        val batch = BlockBatchBuilder.build("batch", 10_000L, events, -1)
        assertEquals(2, batch.stackTable.size)
        assertEquals(listOf(1, 2, 2, 1), batch.samples.map { it.stackId })
        assertEquals(events.flatMap { it.snapshots.single().resolveThreads() }, batch.resolveThreads())
        assertEquals(listOf(listOf(0, 1), listOf(2, 3)), batch.methodTraces.map { it.indices().toList() })
        assertEquals(listOf(150L, 400L), batch.methodTraces.map { it.sampleDuration })
        val restored = Gson().fromJson(batch.toJson(), BlockBatch::class.java)
        assertEquals(batch.resolveThreads().map { it.copy(tid = 0) }, restored.resolveThreads())
        assertFalse(JsonParser.parseString(batch.toJson()).asJsonObject.has("stacks"))
    }

    @Test
    fun `confirmation keeps source and last observed index while recovered block keeps final message`() {
        val message = MessageEvent(seq = 1, type = MessageEventType.SLOW, startUptime = 0,
            messageId = 42, wallDuration = 10_000)
        val buffer = BlockStackBuffer().apply {
            add(thread(300, "sleep"))
            add(thread(450, "sleep"))
        }
        val confirmed = BlockMethodTraceAnalyzer.enrich(event(BlockSnapshotMerger.merge(base(), buffer))
            .copy(confirmSource = ConfirmSource.SIGQUIT_NOT_RESPONDING))
        assertEquals(ConfirmSource.SIGQUIT_NOT_RESPONDING, confirmed.confirmSource)
        val trace = confirmed.snapshots.single().methodTraces.single()
        assertEquals(150L, trace.sampleDuration)
        assertEquals(1, trace.methodTrace.single().lastSample)
        val recovered = BlockSnapshotMerger.merge(base(), buffer, listOf(message))
        assertEquals(listOf(message), recovered.messages)
        assertEquals(2, recovered.samples.size)
    }

    private fun thread(time: Long, vararg frames: String) = ThreadSnapshot(
        tid = 7, name = "main", javaState = "RUNNABLE", stack = frames.toList(),
        boundMessageId = 42, captureUptime = time, captureWallTime = 1_000 + time,
    )

    private fun base() = AnrSnapshot(SnapshotReason.BLOCK_SUSPECT, 0, 1_000)

    private fun event(snapshot: AnrSnapshot) = AnrEvent(
        eventId = "block", processName = "test", state = AnrState.BLOCK,
        confirmSource = ConfirmSource.NONE, snapshots = listOf(snapshot),
    )
}

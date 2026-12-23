package com.anr.trace.stack

import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorVersion
import com.anr.trace.AnrSnapshot
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.anr.trace.SnapshotReason
import com.anr.trace.ThreadSnapshot
import com.anr.trace.asReport
import com.anr.trace.report.BlockBatchBuilder
import com.anr.trace.utils.toJson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockMethodTraceAnalyzerTest {
    @Test
    fun `parent frames count only while repeatedly observed at the top`() {
        val trace = analyze(
            sample(1_000L, "A", "B", "C"),
            sample(1_040L, "A", "B", "D"),
            sample(1_060L, "A", "B"),
            sample(1_080L, "A"),
            sample(1_100L, "A"),
        ).single()
        assertEquals(1001L, trace.messageId)
        assertEquals(1_000L, trace.sampleStartUptime)
        assertEquals(100L, trace.sampleDuration)
        assertEquals(5, trace.sampleCount)
        val node = trace.methodTrace.single()
        assertEquals("A", node.frame)
        assertEquals(20L, node.duration)
        assertEquals(0, node.frameIndex)
        assertEquals(2, node.sampleCount)
        assertEquals(3, node.firstSample)
        assertEquals(4, node.lastSample)
    }

    @Test
    fun `two top hits cover one observed interval even when the next sample changes`() {
        val trace = analyze(
            sample(300, "A", "B", "C"),
            sample(450, "A", "B", "C"),
            sample(600, "A", "B", "D"),
        ).single()
        assertEquals(300L, trace.sampleDuration)
        val node = trace.methodTrace.single()
        assertEquals("C", node.frame)
        assertEquals(2, node.sampleCount)
        assertEquals(150L, node.duration)
    }

    @Test
    fun `repeated stacks use actual sample times and do not invent a final interval`() {
        val trace = analyze(sample(0L, "A", "B"), sample(150L, "A", "B"), sample(390L, "A", "B")).single()
        assertEquals(390L, trace.sampleDuration)
        assertEquals(listOf(390L), trace.methodTrace.map { it.duration })
        assertEquals(listOf(3), trace.methodTrace.map { it.sampleCount })
        assertEquals(2, trace.methodTrace.single().lastSample)
        assertEquals("B", trace.methodTrace.single().frame)
    }

    @Test
    fun `single sample preserves evidence without inventing positive duration candidates`() {
        val trace = analyze(sample(300L, "A", "B")).single()
        assertEquals(0L, trace.sampleDuration)
        assertTrue(trace.methodTrace.isEmpty())
        assertEquals(1, trace.sampleCount)
    }

    @Test
    fun `recursive stack depths split consecutive top observations`() {
        val trace = analyze(
            sample(0L, "A", "B", "B", "X"),
            sample(40L, "A", "B", "B", "Y"),
            sample(60L, "A", "B", "B"),
            sample(70L, "A", "B", "B"),
            sample(80L, "A", "B"),
            sample(95L, "A", "B"),
            sample(100L, "A"),
        ).single()
        val recursive = trace.methodTrace
        assertEquals(listOf("B", "B"), recursive.map { it.frame })
        assertEquals(listOf(0, 0), recursive.map { it.frameIndex })
        assertEquals(listOf(3, 5), recursive.map { it.lastSample })
        assertEquals(listOf(10L, 15L), recursive.map { it.duration })
        assertEquals(listOf(2, 2), recursive.map { it.sampleCount })
    }

    @Test
    fun `same method under different parents and later reentry create new nodes`() {
        val trace = analyze(
            sample(0L, "Root", "Left", "F"),
            sample(20L, "Root", "Left", "F"),
            sample(40L, "Root", "Right", "F"),
            sample(75L, "Root", "Right", "F"),
            sample(80L, "Root", "Left", "F"),
            sample(100L, "Root", "Left", "F"),
        ).single()
        val calls = trace.methodTrace.filter { it.frame == "F" }
        assertEquals(listOf(0, 2, 4), calls.map { it.firstSample })
        assertEquals(listOf(20L, 35L, 20L), calls.map { it.duration })
        assertEquals(listOf(1, 2, 1), calls.map { it.stackId })
        assertEquals(calls, trace.methodTrace)
    }

    @Test
    fun `source line changes split stack intervals while raw frames remain intact`() {
        val first = sample(10L, "example.A.run(A.kt:10)", "example.B.work(B.kt:20)")
        val second = sample(25L, "example.A.run(A.kt:11)", "example.B.work(B.kt:25)")
        val trace = analyze(first, second, second.copy(captureUptime = 40L)).single()
        val node = trace.methodTrace.single()
        assertEquals(2, node.sampleCount)
        assertEquals(15L, node.duration)
        assertEquals("example.B.work(B.kt:25)", node.frame)
        assertEquals("example.B.work(B.kt:20)", first.stack.first())
        assertEquals("example.B.work(B.kt:25)", second.stack.first())
    }

    @Test
    fun `missing time breaks continuity without attributing gap duration`() {
        val result = analyze(sample(0L, "A"), sample(150L, "A").copy(captureUptime = null), sample(600L, "A"))
        assertEquals(2, result.size)
        assertEquals(listOf(listOf(0), listOf(2)), result.map { it.indices().toList() })
        assertTrue(result.all { it.sampleDuration == 0L })
    }

    @Test
    fun `duplicate and backward timestamps start independent windows`() {
        val result = analyze(sample(100L, "A"), sample(140L, "A"), sample(140L, "B"), sample(120L, "C"), sample(130L, "C"))
        assertEquals(listOf(40L, 0L, 10L), result.map { it.sampleDuration })
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3, 4)), result.map { it.indices().toList() })
    }

    @Test
    fun `message and thread changes are never joined even when identity later returns`() {
        val result = analyze(
            sample(0L, "A"),
            sample(10L, "A").copy(boundMessageId = 2002L),
            sample(20L, "A"),
            sample(30L, "A").copy(tid = 8),
        )
        assertEquals(listOf(1001L, 2002L, 1001L, 1001L), result.map { it.messageId })
        assertTrue(result.all { it.sampleDuration == 0L })
    }

    @Test
    fun `empty unknown and malformed samples do not create guessed traces`() {
        val valid = sample(10L, "A")
        val invalid = listOf(
            valid.copy(boundMessageId = 0L),
            valid.copy(tid = 0),
            valid.copy(captureUptime = -1L),
            valid.copy(stack = emptyList()),
            valid.copy(stack = listOf("(Unknown Source)")),
        )
        assertTrue(analyzeSamples(invalid).isEmpty())
        val windows = analyzeSamples(listOf(sample(0L, "A")) + invalid + sample(100L, "A"))
        assertEquals(2, windows.size)
        assertTrue(windows.all { it.sampleDuration == 0L })
    }

    @Test
    fun `independent block enrichment keeps raw evidence and confirmation source`() {
        val original = event(sample(0L, "A", "B"), sample(100L, "A"))
            .copy(confirmSource = ConfirmSource.SIGQUIT_QUEUE_BLOCKED)
        val enriched = BlockMethodTraceAnalyzer.enrich(original)
        assertEquals(original.confirmSource, enriched.confirmSource)
        assertEquals(original.snapshots.single().resolveThreads(), enriched.snapshots.single().resolveThreads())
        assertEquals(original.snapshots.single().messages, enriched.snapshots.single().messages)
        assertTrue(original.snapshots.single().methodTraces.isEmpty())
        assertEquals(100L, enriched.snapshots.single().methodTraces.single().sampleDuration)
    }

    @Test
    fun `anr event is returned unchanged without inferred method trace`() {
        val anr = event(sample(0L, "A"), sample(100L, "A")).copy(state = AnrState.ANR)
        assertSame(anr, BlockMethodTraceAnalyzer.enrich(anr))
        assertTrue(BlockMethodTraceAnalyzer.enrich(anr).snapshots.single().methodTraces.isEmpty())
    }

    @Test
    fun `batch offsets references and keeps separate events of same message separate`() {
        val first = event(sample(100L, "A", "B"), sample(150L, "A"))
        val second = event(sample(600L, "A"), sample(700L, "A"))
        val batch = BlockBatchBuilder.build("batch", 99_000L, listOf(first, second), -1L)
        assertEquals(listOf(50L, 100L), batch.methodTraces.map { it.sampleDuration })
        assertEquals(listOf(listOf(0, 1), listOf(2, 3)), batch.methodTraces.map { it.indices().toList() })
        assertEquals(listOf(first, second).flatMap { it.snapshots.single().resolveThreads() }, batch.resolveThreads())
        assertEquals(AnrMonitorVersion.VALUE, batch.meta.libVersion)
        val json = JsonParser.parseString(batch.toJson()).asJsonObject
        val traces = json.getAsJsonArray("methodTraces")
        assertEquals(2, traces.size())
        assertTraceFields(traces[0].asJsonObject, 100L, 50L)
        assertTraceFields(traces[1].asJsonObject, 600L, 100L)
    }

    @Test
    fun `json exposes only compact sample windows and addressable candidates`() {
        val enriched = BlockMethodTraceAnalyzer.enrich(event(sample(300L, "A", "B"), sample(450L, "A", "B")))
        val json = JsonParser.parseString(enriched.asReport().toJson()).asJsonObject
        val trace = json.getAsJsonArray("snapshots")[0].asJsonObject.getAsJsonArray("methodTraces")[0].asJsonObject
        assertTraceFields(trace, 300L, 150L)
        val nodes = trace.getAsJsonArray("methodTrace")
        assertEquals(1, nodes.size())
        val node = nodes[0].asJsonObject
        assertEquals(setOf("stackId", "frameIndex", "frame", "firstSample", "lastSample",
            "sampleCount", "duration"), node.keySet())
        assertEquals(150L, node.get("duration").asLong)
        assertEquals("B", node.get("frame").asString)
        assertEquals(0, node.get("frameIndex").asInt)
    }

    @Test
    fun `deep changing stacks never promote a shared root`() {
        val stacks = (0..10).map { index ->
            sample(index * 170L, *listOf("Root").plus((1..148).map { "method${index}_$it" }).toTypedArray())
        }
        val trace = analyzeSamples(stacks).single()
        assertTrue(trace.methodTrace.isEmpty())
        assertEquals(1_700L, trace.sampleDuration)
        assertEquals(11, trace.sampleCount)
    }

    @Test
    fun `all positive intervals remain in chronological order without top ten limit`() {
        var time = 0L
        val durations = listOf(1L, 20L, 3L, 40L, 5L, 60L, 7L, 80L, 9L, 100L, 11L, 120L)
        val samples = durations.flatMapIndexed { index, duration ->
            val start = time
            time += duration + 1
            listOf(sample(start, "work$index"), sample(start + duration, "work$index"))
        }
        val trace = analyzeSamples(samples).single()
        assertEquals(durations, trace.methodTrace.map { it.duration })
        trace.methodTrace.forEach { node ->
            assertEquals(node.frame, samples[node.firstSample].stack.first())
        }
        val ties = (0..29).map { sample(it * 150L, "work${it / 2}") }
        val tiedTrace = analyzeSamples(ties).single()
        assertEquals((0..14).map { "work$it" }, tiedTrace.methodTrace.map { it.frame })
    }

    @Test
    fun `two different deep samples retain no candidate and batch indexes restore full stacks`() {
        val common = (1..45).map { "common$it" }
        val first = common + (1..173).map { "text$it" } + "android.graphics.Paint.nGetRunCharacterAdvance"
        val second = common + (1..131).map { "layout$it" } + "androidx.compose.ui.unit.Density.roundToPx"
        val original = event(sample(35727615L, *first.toTypedArray()), sample(35727771L, *second.toTypedArray()))
        val prefix = event(sample(100L, "Other")).copy(eventId = "prefix")
        val batch = BlockBatchBuilder.build("batch", 0L, listOf(prefix, original), -1L)
        val trace = batch.methodTraces.last()
        assertTrue(trace.methodTrace.isEmpty())
        assertEquals(156L, trace.sampleDuration)
        assertEquals(2, trace.sampleCount)
        assertEquals(1, trace.firstSample)
        assertEquals(first.reversed(), batch.resolveThreads()[trace.firstSample].stack)
        assertEquals(second.reversed(), batch.resolveThreads().last().stack)
        val standalone = BlockMethodTraceAnalyzer.enrich(original).snapshots.single()
        assertEquals(trace.copy(firstSample = 0), standalone.methodTraces.single())
        assertEquals(original.snapshots.single().resolveThreads(), standalone.resolveThreads())
    }

    @Test
    fun `batch json keeps only the repeated top with its remapped stack id`() {
        val prefix = event(sample(10, "Other")).copy(eventId = "prefix")
        val block = event(
            sample(100, "A", "B", "C"),
            sample(250, "A", "B", "C"),
            sample(500, "A", "B", "D", "E"),
        )
        val batch = BlockBatchBuilder.build("batch", 999, listOf(prefix, block), -1)
        val json = JsonParser.parseString(batch.toJson()).asJsonObject
        val methods = json.getAsJsonArray("methodTraces")[1].asJsonObject.getAsJsonArray("methodTrace")
        assertEquals(1, methods.size())
        val child = methods[0].asJsonObject
        assertEquals("C", child["frame"].asString)
        assertEquals(150L, child["duration"].asLong)
        assertEquals(1, child["firstSample"].asInt)
        assertEquals(2, child["lastSample"].asInt)
        assertEquals(0, child["frameIndex"].asInt)
        val id = child["stackId"].asInt
        assertEquals(2, id)
        assertEquals(id, json.getAsJsonArray("samples")[1].asJsonObject["stackId"].asInt)
        val stack = json.getAsJsonArray("stackTable").single { it.asJsonObject["stackId"].asInt == id }
        val frames = stack.asJsonObject.getAsJsonArray("frames").map { it.asString }
        assertEquals(listOf("A", "B", "C"), frames.drop(child["frameIndex"].asInt).reversed())
    }

    @Test
    fun `same named native and java frames retain their own source location in candidate json`() {
        val native = "java.lang.Thread.sleep(Native Method)"
        val javaInner = "java.lang.Thread.sleep(Thread.java:450)"
        val javaOuter = "java.lang.Thread.sleep(Thread.java:500)"
        val trace = analyze(
            sample(0L, "Root", javaOuter, javaInner, native),
            sample(100L, "Root", javaOuter, javaInner, native),
            sample(150L, "Root", javaOuter, javaInner),
            sample(175L, "Root", javaOuter, javaInner),
            sample(200L, "Root", javaOuter),
            sample(235L, "Root", javaOuter),
            sample(250L, "Root"),
        ).single()
        assertEquals(listOf(native, javaInner, javaOuter), trace.methodTrace.map { it.frame })
        assertEquals(listOf(100L, 25L, 35L), trace.methodTrace.map { it.duration })
        assertEquals(listOf(0, 0, 0), trace.methodTrace.map { it.frameIndex })
        val nodes = JsonParser.parseString(trace.toJson()).asJsonObject.getAsJsonArray("methodTrace")
        assertEquals(native, nodes[0].asJsonObject.get("frame").asString)
        assertTrue(nodes.all { !it.asJsonObject.has("parentId") })
    }

    @Test
    fun `same sleep top under different callers never merges and non consecutive return stays separate`() {
        val sleep = "java.lang.Thread.sleep(Native Method)"
        val trace = analyze(
            sample(0, "A", "B", sleep), sample(150, "A", "B", sleep),
            sample(350, "A", "X", sleep), sample(850, "A", "B", sleep),
            sample(1850, "A", "B", sleep),
        ).single()
        val sleeps = trace.methodTrace.filter { it.frame == sleep }
        assertEquals(listOf(150L, 1000L), sleeps.map { it.duration })
        assertEquals(listOf(2, 2), sleeps.map { it.sampleCount })
        assertEquals(listOf(0, 3), sleeps.map { it.firstSample })
        assertEquals(listOf(1, 4), sleeps.map { it.lastSample })
        assertEquals(sleeps, trace.methodTrace)
    }

    @Test
    fun `missing dictionary entry breaks interval without charging gap to previous top`() {
        val encoded = event(sample(0L, "A")).snapshots.single()
        val valid = encoded.samples.single()
        val samples = listOf(valid, valid.copy(captureUptime = 150L),
            valid.copy(stackId = 999, captureUptime = 300L), valid.copy(captureUptime = 900L))
        val traces = BlockMethodTraceAnalyzer.analyze(encoded.stackTable, samples)
        assertEquals(listOf(listOf(0, 1), listOf(3)), traces.map { it.indices().toList() })
        assertEquals(150L, traces.first().methodTrace.single().duration)
        assertEquals(1, traces.first().methodTrace.single().lastSample)
        assertTrue(traces.last().methodTrace.isEmpty())
    }

    @Test
    fun `identical stack ids only read the top once regardless of depth or sample count`() {
        var reads = 0
        val frames = object : AbstractList<String>() {
            override val size: Int = 10_000
            override fun get(index: Int): String {
                check(index == 0) { "Analysis must not traverse parent frames" }
                reads++
                return "java.lang.Thread.sleep(Native Method)"
            }
        }
        val samples = (0..30).map { index ->
            StackSample(7, 7, "main", "TIMED_WAITING", boundMessageId = 1001, captureUptime = index * 150L)
        }
        val trace = BlockMethodTraceAnalyzer.analyze(listOf(StackTableEntry(7, frames)), samples).single()
        assertEquals(1, reads)
        assertEquals(4500L, trace.methodTrace.single().duration)
        assertEquals(31, trace.methodTrace.single().sampleCount)
    }

    private fun assertTraceFields(trace: JsonObject, startUptime: Long, duration: Long) {
        assertEquals(setOf("messageId", "threadId", "sampleStartUptime", "sampleDuration", "firstSample",
            "sampleCount", "methodTrace"), trace.keySet())
        assertEquals(startUptime, trace.get("sampleStartUptime").asLong)
        assertEquals(duration, trace.get("sampleDuration").asLong)
        assertFalse(trace.has("algorithmVersion"))
        assertFalse(trace.has("windowStartUptime"))
        assertFalse(trace.has("windowEndTime"))
    }

    private fun analyze(vararg samples: ThreadSnapshot) = analyzeSamples(samples.toList())

    private fun analyzeSamples(samples: List<ThreadSnapshot>): List<BlockMethodTrace> {
        val encoded = AnrSnapshot(SnapshotReason.BLOCK_SUSPECT, 0L, 0L).withSamples(samples)
        return BlockMethodTraceAnalyzer.analyze(encoded.stackTable, encoded.samples)
    }

    private fun sample(time: Long, vararg rootToLeaf: String) = ThreadSnapshot(
        tid = 7,
        name = "main",
        javaState = "RUNNABLE",
        stack = rootToLeaf.reversed(),
        boundMessageId = 1001L,
        captureUptime = time,
    )

    private fun event(vararg samples: ThreadSnapshot) = AnrEvent(
        eventId = "event",
        processName = "test.app",
        state = AnrState.BLOCK,
        confirmSource = ConfirmSource.NONE,
        snapshots = listOf(AnrSnapshot(
            reason = SnapshotReason.BLOCK_SUSPECT,
            captureUptime = 0L,
            captureWallTime = 0L,
        ).withSamples(samples.toList())),
    )
}

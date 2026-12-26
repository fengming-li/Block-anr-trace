package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.anr.trace.QueueDelayEvidence
import com.anr.trace.block.DetectorSchedulingBaseline
import com.anr.trace.block.ProcStatReader
import com.google.gson.JsonParser
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class BlockEventStorageTest {
    @Test
    fun `both block files retain only the normal baselines preceding a late check`() {
        var now = 100L
        val baseline = DetectorSchedulingBaseline(
            readDetector = { ProcStatReader.parseScheduling("100 20 1") },
            readMain = { ProcStatReader.parseScheduling("300 40 2") },
            uptimeMillis = { now },
            readDetectorContext = { ProcStatReader.SchedulingContext(0, "/top-app", "0-1") },
        )
        repeat(4) {
            baseline.observe(dueAt = now - 2, enteredAt = now)
            now += 10_000
        }
        val late = requireNotNull(baseline.observe(dueAt = now - 6_205, enteredAt = now - 5))
        val block = AnrEvent("ordinary", "test", AnrState.BLOCK, ConfirmSource.NONE, detectorScheduling = late)
        val dir = Files.createTempDirectory("baseline-storage").toFile()
        val queue = EventStorageQueue()
        val blocks = BlockEventStorage(AnrMonitorConfig(), queue, directory = { dir }, log = {})
        val flushed = CountDownLatch(1)
        try {
            assertTrue(blocks.enqueueOrdinary(block))
            assertTrue(blocks.enqueueImmediate(block.copy(
                eventId = "confirmed", confirmSource = ConfirmSource.SIGQUIT_QUEUE_BLOCKED,
            )))
            queue.close { blocks.flushOnClose(); flushed.countDown() }
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            val reports = dir.listFiles()!!.map { JsonParser.parseString(it.readText()).asJsonObject }
            assertEquals(2, reports.size)
            assertEquals(1, reports.count { it.has("batchId") })
            for (report in reports) {
                assertEquals("BLOCK", report["reportKind"].asString)
                val event = report.getAsJsonArray("events").single().asJsonObject
                assertEquals(event["eventId"].asString == "ordinary", report.has("batchId"))
                val scheduling = event.getAsJsonObject("detectorScheduling")
                assertEquals(6_200L, scheduling["lateMs"].asLong)
                assertEquals(30_100L, scheduling["baselineUptime"].asLong)
                assertEquals(40_100L, scheduling["observedUptime"].asLong)
                assertEquals(0, scheduling["detectorNice"].asInt)
                assertEquals("/top-app", scheduling["detectorCgroup"].asString)
                assertEquals("0-1", scheduling["detectorCpusAllowed"].asString)
                assertFalse(scheduling.has("mainThreadNice"))
                assertFalse(scheduling.has("mainThreadCgroup"))
                assertFalse(scheduling.has("mainThreadCpusAllowed"))
                assertFalse(scheduling.has("postedUptime"))
                assertFalse(scheduling.has("dueUptime"))
                assertFalse(scheduling.has("enteredUptime"))
                val history = scheduling.getAsJsonArray("baselineHistory")
                assertEquals(listOf(10_100L, 20_100L, 30_100L), history.map { it.asJsonObject["observedUptime"].asLong })
                val last = history.last().asJsonObject
                assertFalse(last.has("detectorNice"))
                assertFalse(last.has("detectorCgroup"))
                assertFalse(last.has("detectorCpusAllowed"))
                assertEquals(2L, last["lateMs"].asLong)
                assertEquals(100L, last["detectorRunningNs"].asLong)
                assertEquals(20L, last["detectorWaitNs"].asLong)
                assertEquals(300L, last["mainRunningNs"].asLong)
                assertEquals(40L, last["mainWaitNs"].asLong)
            }
        } finally {
            queue.close {}
            dir.deleteRecursively()
        }
    }

    @Test
    fun `probe report is immediately readable independently of ordinary batch and shares its quota`() {
        val dir = Files.createTempDirectory("delay-storage").toFile()
        val queue = EventStorageQueue()
        val blocks = BlockEventStorage(AnrMonitorConfig(blockBatchWindowMs = 60_000, maxEventsPerLaunch = 2),
            queue, directory = { dir }, log = {})
        val ordinary = AnrEvent("ordinary", "test", AnrState.BLOCK, ConfirmSource.NONE)
        val delayed = ordinary.copy(
            eventId = "probe",
            queueDelay = QueueDelayEvidence(1_000, 6_000, 5_000),
        )
        val file = dir.resolve("BLOCK-probe.json")
        fun drain() {
            val barrier = CountDownLatch(1)
            assertTrue(queue.submit { barrier.countDown() })
            assertTrue(barrier.await(5, TimeUnit.SECONDS))
        }
        try {
            blocks.enqueueOrdinary(ordinary)
            blocks.enqueueOrdinary(delayed)
            drain()
            assertEquals(listOf(file), dir.listFiles()!!.toList())
            val initial = JsonParser.parseString(file.readText()).asJsonObject
            assertEquals("BLOCK", initial["reportKind"].asString)
            val event = initial.getAsJsonArray("events").single().asJsonObject
            assertFalse(event.has("blockReason"))
            assertFalse(initial.has("batchId"))
            assertEquals("NONE", event["confirmSource"].asString)
            val evidence = initial.getAsJsonObject("queueDelay")
            assertEquals(setOf("scheduledUptime", "observedUptime", "thresholdMs"), evidence.keySet())
            assertEquals(1_000L, evidence["scheduledUptime"].asLong)
            assertEquals(6_000L, evidence["observedUptime"].asLong)
            assertEquals(5_000L, evidence["thresholdMs"].asLong)
            blocks.enqueueOrdinary(delayed.copy(eventId = "over-quota"))
            drain()
            assertEquals(listOf(file), dir.listFiles()!!.toList())
        } finally {
            val closed = CountDownLatch(1)
            queue.close { blocks.flushOnClose(); closed.countDown() }
            closed.await(5, TimeUnit.SECONDS)
            dir.deleteRecursively()
        }
    }

    @Test
    fun `confirmed block is written before pending batch and close drains the next batch`() {
        val dir = Files.createTempDirectory("block-storage").toFile()
        val queue = EventStorageQueue()
        val firstQueued = CountDownLatch(1)
        val flushed = CountDownLatch(1)
        val written = mutableListOf<String>()
        val blocks = BlockEventStorage(
            AnrMonitorConfig(blockBatchWindowMs = 60_000),
            queue,
            directory = { dir },
            log = { message -> written.add(message) },
        )
        val first = AnrEvent("first", "test", AnrState.BLOCK, ConfirmSource.NONE)
        try {
            assertTrue(blocks.enqueueOrdinary(first))
            queue.submit { firstQueued.countDown() }
            assertTrue(firstQueued.await(5, TimeUnit.SECONDS))
            assertTrue(dir.listFiles()!!.isEmpty())
            assertTrue(blocks.enqueueImmediate(first.copy(
                eventId = "confirmed", confirmSource = ConfirmSource.SIGQUIT_QUEUE_BLOCKED,
            )))
            assertTrue(blocks.enqueueOrdinary(first.copy(eventId = "last")))
            queue.close {
                blocks.flushOnClose()
                flushed.countDown()
            }
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            assertFalse(blocks.enqueueOrdinary(first))
            assertEquals(3, written.size)
            assertTrue(written.first().contains("BLOCK-confirmed.json"))
            val files = dir.listFiles()!!
            assertEquals(3, files.size)
            val batches = files.mapNotNull { file ->
                val report = JsonParser.parseString(file.readText()).asJsonObject
                if (!report.has("batchId")) return@mapNotNull null
                assertEquals("BLOCK-${report["batchId"].asString}.json", file.name)
                report
            }
            assertEquals(2, batches.size)
            assertEquals(setOf("first", "last"), batches.map { report ->
                val events = report.getAsJsonArray("events")
                events.single().asJsonObject.get("eventId").asString
            }.toSet())
        } finally {
            queue.close {}
            dir.deleteRecursively()
        }
    }

    @Test
    fun `closing while a trace is busy keeps queued blocks together in the final batch`() {
        val dir = Files.createTempDirectory("block-close").toFile()
        val queue = EventStorageQueue()
        val blocks = BlockEventStorage(AnrMonitorConfig(), queue, directory = { dir }, log = {})
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val flushed = CountDownLatch(1)
        try {
            queue.submitHistory(listOf(1).iterator()) {
                started.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val first = AnrEvent("first", "test", AnrState.BLOCK, ConfirmSource.NONE)
            assertTrue(blocks.enqueueOrdinary(first))
            assertTrue(blocks.enqueueOrdinary(first.copy(eventId = "second")))
            queue.close {
                blocks.flushOnClose()
                flushed.countDown()
            }
            resume.countDown()
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            val batch = JsonParser.parseString(dir.listFiles()!!.single().readText()).asJsonObject
            val ids = batch.getAsJsonArray("events").map { it.asJsonObject.get("eventId").asString }
            assertEquals(listOf("first", "second"), ids)
        } finally {
            resume.countDown()
            queue.close {}
            dir.deleteRecursively()
        }
    }
}

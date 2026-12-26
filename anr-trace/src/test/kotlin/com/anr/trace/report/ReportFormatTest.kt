package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorVersion
import com.anr.trace.AnrSnapshot
import com.anr.trace.AnrState
import com.anr.trace.BlockBatch
import com.anr.trace.ConfirmSource
import com.anr.trace.EventMeta
import com.anr.trace.QueueDelayEvidence
import com.anr.trace.SingleEventReport
import com.anr.trace.SignalEvidence
import com.anr.trace.SnapshotReason
import com.anr.trace.SystemAnrInfo
import com.anr.trace.ThreadSnapshot
import com.anr.trace.anr.HistoricalAnrReport
import com.anr.trace.anr.HistoricalExitDetails
import com.anr.trace.anr.HistoricalTrace
import com.anr.trace.asReport
import com.anr.trace.stack.BlockMethodTraceAnalyzer
import com.anr.trace.stack.withSamples
import com.anr.trace.writeTo
import com.anr.trace.utils.fromLocalJson
import com.anr.trace.utils.toJson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ReportFormatTest {
    private val id = "7352f51f-7608-389c-b4e1-03f7fbecc23d"
    private val meta = EventMeta(
        channel = "PRINTER+SIGQUIT", androidSdk = 34,
        buildType = "release", versionName = "1.3.2.48", versionCode = 1030248L,
    )
    private val block = AnrEvent(
        id, "app", AnrState.BLOCK, ConfirmSource.SIGQUIT_QUEUE_BLOCKED,
        scene = "Home", messageId = 2121, meta = meta, createdWallTime = 1000L,
        snapshots = listOf(AnrSnapshot(SnapshotReason.BLOCK_SUSPECT, 200, 900)
            .withSamples(listOf(ThreadSnapshot(42, "main", "RUNNABLE", stack = listOf("A.run(A.kt:1)"),
                boundMessageId = 2121, captureUptime = 200, captureWallTime = 900)))),
    )

    private fun checkFile(file: File, kind: String, expectedName: String, time: Long): JsonObject {
        assertEquals(expectedName, file.name)
        val json = JsonParser.parseString(file.readText()).asJsonObject
        assertEquals(kind, json["reportKind"].asString)
        val keys = json.keySet().toList()
        assertEquals(keys.indexOf("reportKind") + 1, keys.indexOf("events"))
        assertFalse(json.has("processName"))
        assertFalse(json.has("stackEncoding"))
        json.getAsJsonArray("snapshots")?.forEach { assertFalse(it.asJsonObject.has("stackEncoding")) }
        assertEquals(time, json["createdWallTime"].asLong)
        val info = json.getAsJsonObject("meta")
        assertEquals("app", info["processName"].asString)
        assertEquals("release", info["buildType"].asString)
        assertEquals("1.3.2.48", info["versionName"].asString)
        assertTrue(info["versionCode"].asJsonPrimitive.isNumber)
        assertEquals(1030248L, info["versionCode"].asLong)
        assertEquals(34, info["androidSdk"].asInt)
        assertEquals(if (kind == "ANR_EXIT") "EXIT_INFO" else meta.channel, info["channel"].asString)
        assertEquals(AnrMonitorVersion.VALUE, info["libVersion"].asString)
        for (key in listOf("type", "buildType", "versionName", "versionCode",
            "eventId", "messageId", "reportId", "state", "protocolVersion",
            "associationStatus", "blockEventIds", "scene", "foreground", "confirmSource", "blockEventId")) {
            assertFalse("Unexpected top-level $key", json.has(key))
        }
        assertEquals(kind == "ANR_EXIT", json.has("exitId"))
        for (entry in json.getAsJsonArray("events")) {
            assertFalse(entry.asJsonObject.has("processName"))
            assertFalse(entry.asJsonObject.has("reportKind"))
            assertFalse(entry.asJsonObject.has("blockEventId"))
            assertFalse(entry.asJsonObject.has("snapshots"))
            assertFalse(entry.asJsonObject.has("samples"))
            assertFalse(entry.asJsonObject.has("trace"))
        }
        return json
    }

    @Test fun batchDoesNotAttributeMixedBuildsToFirstEvent() {
        val other = block.copy(meta = meta.copy(buildType = "debug", versionCode = 1030249L))
        val batch = BlockBatchBuilder.build("batch", 4000, listOf(block, other), -1)
        assertEquals(EventMeta(channel = meta.channel, androidSdk = 34), batch.meta)
    }

    @Test fun workerProcessNameStaysInPayloadOnly() {
        val directory = Files.createTempDirectory("worker-report").toFile()
        try {
            val worker = block.copy(processName = "app:worker")
            val single = worker.asReport().writeTo(directory)
            val recovered = worker.copy(confirmSource = ConfirmSource.NONE)
            val batch = BlockBatchBuilder.build("batch", 4000, listOf(recovered), -1).writeTo(directory)
            assertEquals("BLOCK-$id.json", single.name)
            assertEquals("BLOCK-batch.json", batch.name)
            for (file in listOf(single, batch)) {
                assertEquals("app:worker", JsonParser.parseString(file.readText()).asJsonObject
                    .getAsJsonObject("meta")["processName"].asString)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun oldAndNewReportsRestoreTheSameProcessAndDictionary() {
        val batch = BlockBatchBuilder.build("b", 4000, listOf(block), -1)
        for (report in listOf(block.asReport(), batch)) {
            val tree = JsonParser.parseString(report.toJson()).asJsonObject
            val current = tree.toString()
            tree.add("processName", tree.getAsJsonObject("meta").remove("processName"))
            if (report is BlockBatch) tree.addProperty("reportKind", "BLOCK_BATCH")
            val stack = if (report is BlockBatch) tree else tree.getAsJsonArray("snapshots")[0].asJsonObject
            stack.addProperty("stackEncoding", "DICTIONARY_V1")
            for (raw in listOf(current, tree.toString())) {
                if (report is BlockBatch) {
                    val restored = requireNotNull(raw.fromLocalJson<BlockBatch>())
                    assertEquals("app", restored.processName)
                    assertEquals("DICTIONARY_V1", restored.stackEncoding)
                    assertEquals(current, restored.toJson())
                } else {
                    val restored = requireNotNull(raw.fromLocalJson<SingleEventReport>())
                    assertEquals("app", restored.processName)
                    assertEquals("DICTIONARY_V1", restored.snapshots!!.single().stackEncoding)
                    assertEquals(current, restored.toJson())
                }
            }
        }
    }

    @Test fun legacyDelayKeepsProbeEvidenceAndSnapshotReasonWithoutAnrConfirmation() {
        val probe = block.copy(
            confirmSource = ConfirmSource.NONE, messageId = null,
            queueDelay = QueueDelayEvidence(100, 600, 500),
            snapshots = listOf(AnrSnapshot(SnapshotReason.QUEUE_DELAY, 600, 900)),
        ).asReport()
        val old = JsonParser.parseString(probe.toJson()).asJsonObject
        old.getAsJsonArray("events").single().asJsonObject.addProperty("confirmSource", "QUEUE_DELAY")
        val restored = requireNotNull(old.toString().fromLocalJson<SingleEventReport>())
        assertEquals(ConfirmSource.NONE, restored.events.single().confirmSource)
        assertEquals(SnapshotReason.QUEUE_DELAY, restored.snapshots!!.single().reason)
        assertEquals(probe.toJson(), restored.toJson())
    }

    @Test fun fourFilesShareHeaderAndOnlySingleEventsUseEventSuffix() {
        val directory = Files.createTempDirectory("report-format").toFile()
        try {
            val standalone = BlockMethodTraceAnalyzer.enrich(block).asReport().writeTo(directory)
            val blockJson = checkFile(standalone, "BLOCK", "BLOCK-$id.json", 1000)
            assertFalse(blockJson.has("batchId"))
            assertFalse(blockJson.has("queueDelay"))
            val blockEvent = blockJson.getAsJsonArray("events").single().asJsonObject
            assertEquals(id, blockEvent["eventId"].asString)
            assertEquals("SIGQUIT_QUEUE_BLOCKED", blockEvent["confirmSource"].asString)
            assertEquals(1, blockJson.getAsJsonArray("snapshots").single().asJsonObject.getAsJsonArray("samples").size())

            val anr = block.copy(state = AnrState.ANR, snapshots = emptyList(),
                signalEvidence = SignalEvidence(99, 1000, -1, 200, true),
                systemAnrInfo = SystemAnrInfo("AVAILABLE", 1100, 300, 42))
            val live = checkFile(CurrentAnrReportWriter.write(directory, anr), "ANR", "ANR-$id.json", 1000)
            assertTrue(live.has("signalEvidence") && live.has("systemAnrInfo"))
            val signal = live.getAsJsonArray("events").single().asJsonObject
            assertEquals(id, signal["eventId"].asString)
            assertEquals(2121L, signal["messageId"].asLong)

            val exit = HistoricalAnrReport(id, "app", 3000, 600,
                HistoricalExitDetails(42, 2000, 100, 123),
                HistoricalTrace("COMPLETE", "ART", 3, 1024),
                meta = anr.meta.copy(channel = "EXIT_INFO"),
                exitId = "exit-1", associationStatus = "MATCHED_ART_TIME")
            val history = checkFile(HistoricalReportWriter.write(directory, exit), "ANR_EXIT", "ANR_EXIT-$id.json", 3000)
            assertEquals("exit-1", history["exitId"].asString)
            assertFalse(history.has("collectorType"))
            assertFalse(history.has("systemLoad"))
            assertFalse(history.getAsJsonObject("exitInfo").has("description"))
            assertEquals("ART", history.getAsJsonObject("trace")["text"].asString)
            val linked = history.getAsJsonArray("events").single().asJsonObject
            assertEquals(id, linked["eventId"].asString)
            assertEquals("MATCHED_ART_TIME", linked["associationStatus"].asString)

            val first = block.copy(eventId = "first", messageId = 1213, confirmSource = ConfirmSource.NONE,
                snapshots = emptyList())
            val second = first.copy(eventId = "second", messageId = 1214, foreground = false, scene = "Settings")
            val batch = BlockBatchBuilder.build("batch-1", 4000, listOf(first, second), -1)
            val grouped = checkFile(batch.writeTo(directory), "BLOCK", "BLOCK-batch-1.json", 4000)
            assertFalse(grouped.has("queueDelay"))
            val events = grouped.getAsJsonArray("events").map { it.asJsonObject }
            assertEquals("batch-1", grouped["batchId"].asString)
            assertEquals(listOf("first", "second"), events.map { it["eventId"].asString })
            assertEquals(listOf(1213L, 1214L), events.map { it["messageId"].asLong })
            assertEquals(listOf(true, false), events.map { it["foreground"].asBoolean })
            assertEquals(listOf("Home", "Settings"), events.map { it["scene"].asString })
            assertEquals(4, directory.listFiles()!!.size)
            assertEquals(blockJson, JsonParser.parseString(standalone.readText()))
            assertEquals(live, JsonParser.parseString(File(directory, "ANR-$id.json").readText()))
        } finally {
            directory.deleteRecursively()
        }
    }
}

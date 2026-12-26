package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.anr.trace.EventMeta
import com.anr.trace.SignalEvidence
import com.anr.trace.SystemAnrInfo
import com.anr.trace.anr.HistoricalAnrIdentity
import com.anr.trace.anr.HistoricalAnrReport
import com.anr.trace.anr.HistoricalExitDetails
import com.anr.trace.anr.HistoricalTrace
import com.anr.trace.anr.SignalAnrDecision
import com.anr.trace.timeline.MainThreadTimeline
import com.anr.trace.utils.toJson
import com.anr.trace.writeTo
import com.google.gson.JsonParser
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class AnrReportLinkTest {
    private val signalTime = 1_797_213_665_880L
    private val header = "----- pid 42 at 2026-12-14 10:01:05.880710086+0800 -----\nCmd line: app\n"
    private val eventId = UUID.randomUUID().toString()

    private fun signal(id: String = eventId, wall: Long = signalTime, pid: Int = 42) = AnrEvent(
        id, "app", AnrState.ANR, ConfirmSource.SIGQUIT_QUEUE_BLOCKED,
        signalEvidence = SignalEvidence(99, 1000, -1, 3193795, true),
        systemAnrInfo = SystemAnrInfo("AVAILABLE", wall + 7945, 3201740, pid),
    )

    private fun history(text: String = header, pid: Int = 42): HistoricalAnrReport {
        val exit = signalTime + 20373
        return HistoricalAnrReport(
            HistoricalAnrIdentity.of("app", pid, exit, 6), "app", exit + 10000, 50000,
            HistoricalExitDetails(pid, exit, 100, 0),
            HistoricalTrace("COMPLETE", text, text.length, 1024),
        )
    }

    @Test fun sameMessageSharesIdRegardlessOfCloseOrderWithoutCrossSessionReuse() {
        val ids = AnrReportIds()
        val block = ids.eventIdForMessage(3542)
        assertEquals(block, ids.tryConfirm(3542))
        val firstSignal = ids.tryConfirm(3543)
        assertEquals(firstSignal, ids.eventIdForMessage(3543))
        assertNotEquals(block, firstSignal)
        assertNotEquals(block, AnrReportIds().eventIdForMessage(3542))
        assertNull(ids.tryConfirm(3543))
        assertNull(ids.tryConfirm(3542))
        assertNotEquals(ids.tryConfirm(0), ids.tryConfirm(0))
    }

    @Test fun repeatedSignalAfterCandidateReleaseDoesNotOverwriteFirstReportOrBlockNextMessage() {
        val ids = AnrReportIds()
        val directory = Files.createTempDirectory("single-confirm").toFile()
        try {
            val blockId = ids.eventIdForMessage(4161)
            assertFalse(ids.isConfirmed(4161))
            assertNull(SignalAnrDecision.confirmSource(queueBlocked = false, notResponding = false))
            assertFalse(ids.isConfirmed(4161))
            val first = requireNotNull(ids.tryConfirm(4161))
            assertEquals(blockId, first)
            val file = CurrentAnrReportWriter.write(directory, signal(first))
            val original = file.readText()
            assertTrue(ids.isConfirmed(4161))
            assertNull(ids.tryConfirm(4161))
            assertFalse(ids.isConfirmed(0))
            val unknown = requireNotNull(ids.tryConfirm(0))
            assertNotEquals(first, unknown)
            assertNull(ids.tryConfirm(4161))
            assertFalse(ids.isConfirmed(4162))
            val next = requireNotNull(ids.tryConfirm(4162))
            assertEquals(ids.eventIdForMessage(4162), next)
            CurrentAnrReportWriter.write(directory, signal(next))
            assertEquals(2, directory.listFiles()!!.size)
            assertEquals(original, file.readText())
        } finally { directory.deleteRecursively() }
    }

    @Test fun delayedSignalUsesActualDispatchIntervalAndNeverClosesNewMessage() {
        val timeline = MainThreadTimeline(AnrMonitorConfig()) { 0L }
        timeline.onDispatchStart("fast", 100)
        timeline.onDispatchEnd(140)
        timeline.onDispatchStart("A", 150)
        assertEquals(2L, timeline.messageIdAtSignal(500))
        timeline.onDispatchEnd(10154)
        timeline.onDispatchStart("B", 10200)
        assertEquals(2L, timeline.messageIdAtSignal(8667))
        assertEquals(0L, timeline.messageIdAtSignal(120))
        assertEquals(0L, timeline.messageIdAtSignal(149))
        assertEquals(2L, timeline.messageIdAtSignal(150))
        assertEquals(2L, timeline.messageIdAtSignal(10153))
        assertEquals(0L, timeline.messageIdAtSignal(10154))
        assertEquals(3L, timeline.messageIdAtSignal(10300))
    }

    @Test fun batchContainsOnlyBlockIdentitiesAndKeepsSeparateBatchId() {
        val ids = AnrReportIds()
        val events = listOf(3542L, 3558L).map { message ->
            AnrEvent(ids.eventIdForMessage(message), "app", AnrState.BLOCK, ConfirmSource.NONE, messageId = message)
        }
        val batch = BlockBatchBuilder.build("batch", 0, events, -1)
        val json = JsonParser.parseString(batch.toJson()).asJsonObject
        assertEquals("batch", json.get("batchId").asString)
        assertFalse(json.has("blockEventIds"))
        val links = json.getAsJsonArray("events").associate {
            it.asJsonObject.get("messageId").asLong to it.asJsonObject.get("eventId").asString
        }
        assertEquals(2, links.size)
        assertEquals(ids.tryConfirm(3542), links[3542L])
        assertEquals(ids.eventIdForMessage(3558), links[3558L])
    }

    @Test fun lateAnrLinksOnlyItsOwnEventInAnAlreadyWrittenBatch() {
        val ids = AnrReportIds()
        val directory = Files.createTempDirectory("late-anr-batch").toFile()
        try {
            val recovered = listOf(101L, 102L).map { messageId ->
                AnrEvent(ids.eventIdForMessage(messageId), "app", AnrState.BLOCK,
                    ConfirmSource.NONE, messageId = messageId)
            }
            val batch = BlockBatchBuilder.build("batch", 1000, recovered, -1).writeTo(directory)
            val confirmedId = requireNotNull(ids.tryConfirm(102L))
            val live = CurrentAnrReportWriter.write(directory, signal(confirmedId).copy(messageId = 102L))
            val liveEvent = JsonParser.parseString(live.readText()).asJsonObject.getAsJsonArray("events").single()
            val entries = JsonParser.parseString(batch.readText()).asJsonObject.getAsJsonArray("events")
            val match = entries.single { it.asJsonObject["eventId"] == liveEvent.asJsonObject["eventId"] }.asJsonObject
            assertEquals(102L, match["messageId"].asLong)
            assertEquals("NONE", match["confirmSource"].asString)
            assertEquals(2, directory.listFiles()!!.size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun matchesArtTimeEvenAfterUploadAndDelayedExitPreservingStableDedupId() {
        val directory = Files.createTempDirectory("anr-correlation").toFile()
        try {
            val original = signal().copy(meta = EventMeta(
                buildType = "release", versionName = "1.3.2.48", versionCode = 1030248L,
            ))
            val current = CurrentAnrReportWriter.write(directory, original)
            assertEquals("ANR-CPUInfo-$eventId.json", current.name)
            val records = AnrExitLinks.remember(emptySet(), original)
            assertTrue(current.delete())
            val exit = history()
            val pending = HistoricalReportWriter.write(directory,
                exit.copy(trace = HistoricalTrace("UNAVAILABLE", maxBytes = 1024)))
            val linked = AnrExitLinks.associate(exit, records.toSet())
            assertEquals(eventId, linked.eventId)
            assertEquals("MATCHED_ART_TIME", linked.associationStatus)
            assertEquals(exit.eventId, linked.exitId)
            val file = HistoricalReportWriter.write(directory, linked)
            assertFalse(pending.exists())
            assertEquals("ANR-EXIT-SystemInfo-$eventId.json", file.name)
            val json = JsonParser.parseString(file.readText()).asJsonObject
            assertEquals(exit.exitId, json["exitId"].asString)
            assertFalse(json.has("type"))
            val meta = json.getAsJsonObject("meta")
            assertEquals("release", meta["buildType"].asString)
            assertEquals("1.3.2.48", meta["versionName"].asString)
            assertEquals(1030248L, meta["versionCode"].asLong)
            assertEquals("EXIT_INFO", meta["channel"].asString)
            assertFalse(json.has("collectorType"))
            assertEquals(file, HistoricalReportWriter.write(directory, linked))
            assertEquals(1, directory.listFiles()!!.size)
        } finally { directory.deleteRecursively() }
    }

    @Test fun recoveredAnrMatchesOnlyItsOwnArtDumpWhenTaskIsRemovedLater() {
        val older = signal(UUID.randomUUID().toString(), signalTime - 120_000)
        val links = AnrExitLinks.remember(AnrExitLinks.remember(emptySet(), older), signal())
        val exit = history().let { it.copy(exitInfo = it.exitInfo.copy(subsequentExitReason = 10)) }

        assertEquals(setOf(42), AnrExitLinks.signalPids(links))
        val recovered = requireNotNull(AnrExitLinks.resolveForCollection(exit, links))
        assertEquals(eventId, recovered.eventId)
        assertEquals(10, recovered.exitInfo.subsequentExitReason)
        assertEquals("MATCHED_ART_TIME", recovered.associationStatus)
        assertNull(AnrExitLinks.resolveForCollection(exit, emptySet()))
        assertNull(AnrExitLinks.resolveForCollection(exit, AnrExitLinks.remember(emptySet(), older)))
        assertNull(AnrExitLinks.resolveForCollection(
            exit.copy(trace = HistoricalTrace("UNAVAILABLE", maxBytes = 1024)), links,
        ))
        assertEquals(history(), AnrExitLinks.resolveForCollection(history(), emptySet()))
    }

    @Test fun linkedExitUsesOriginalTypeAndKeepsFirstSignalOnRetry() {
        for (type in listOf("debug", "release", "unknown")) {
            val meta = EventMeta(buildType = type, versionName = "测试|beta", versionCode = 1L shl 33)
            val event = signal().copy(meta = meta)
            val records = AnrExitLinks.remember(emptySet(), event)
            assertEquals(records, AnrExitLinks.remember(records, event.copy(meta = EventMeta())))
            val linked = AnrExitLinks.associate(history(), records)
            assertEquals(eventId, linked.eventId)
            assertEquals(meta.copy(channel = "EXIT_INFO"), linked.meta)
        }
    }

    @Test fun legacyIndexStillLinksAndMissingOrInvalidTypeRemainsUnknown() {
        val legacy = "$signalTime|42|$eventId"
        for (record in listOf(legacy, "$signalTime|42|invalid|$eventId")) {
            val linked = AnrExitLinks.associate(history(), setOf(record))
            assertEquals(eventId, linked.eventId)
            assertEquals("MATCHED_ART_TIME", linked.associationStatus)
            assertEquals(EventMeta(channel = "EXIT_INFO"), linked.meta)
        }
        val old = "$signalTime|42|debug|$eventId"
        assertEquals(EventMeta(channel = "EXIT_INFO", buildType = "debug"),
            AnrExitLinks.associate(history(), setOf(old)).meta)
        val records = AnrExitLinks.remember(emptySet(), signal().copy(meta = EventMeta(buildType = "debug")))
        assertEquals("debug", AnrExitLinks.associate(history(), records + legacy).meta.buildType)
        assertEquals("unknown", AnrExitLinks.associate(history(), records + "$signalTime|42|release|$eventId").meta.buildType)
        val other = "$signalTime|42|${UUID.randomUUID()}"
        assertEquals(history(), AnrExitLinks.associate(history(), records + other))
    }

    @Test fun conflictingVersionsKeepOnlyTheKnownBuildType() {
        val first = EventMeta(buildType = "release", versionName = "1.0", versionCode = 1)
        val second = first.copy(versionName = "2.0", versionCode = 2)
        val records = AnrExitLinks.remember(emptySet(), signal().copy(meta = first)) +
            AnrExitLinks.remember(emptySet(), signal().copy(meta = second))
        val linked = AnrExitLinks.associate(history(), records)
        assertEquals(eventId, linked.eventId)
        assertEquals(EventMeta(channel = "EXIT_INFO", buildType = "release"), linked.meta)
    }

    @Test fun rejectsAmbiguousStaleWrongPidWrongProcessAndMalformedEvidence() {
        val records = AnrExitLinks.remember(emptySet(), signal())
        val ambiguous = AnrExitLinks.remember(records, signal(UUID.randomUUID().toString(), signalTime + 100))
        assertEquals("UNLINKED", AnrExitLinks.associate(history(), ambiguous).associationStatus)
        for (report in listOf(history(pid = 11), history(header.replace("app", "app:worker")),
            history(header.replace("+0800", "")), history(header.replace("2026-12", "2026-02")),
            history(header.replace("10:01:05", "10:01:08")), history(""),
            history().copy(trace = HistoricalTrace("ERROR", header, maxBytes = 1024)))) {
            assertEquals(report, AnrExitLinks.associate(report, records))
        }
        assertEquals(history(), AnrExitLinks.associate(history(), setOf("$signalTime|42|../bad")))
        assertEquals(history(), AnrExitLinks.associate(history(), AnrExitLinks.remember(emptySet(), signal(pid = 12))))
    }

    @Test fun retriesKeepFirstTimestampAndIndexIsBounded() {
        val first = AnrExitLinks.remember(emptySet(), signal())
        assertEquals(first, AnrExitLinks.remember(first, signal(wall = signalTime + 9999)))
        var records = first
        repeat(65) { i ->
            records = AnrExitLinks.remember(records, signal(UUID.randomUUID().toString(), signalTime + 5000L + i))
        }
        assertEquals(64, records.size)
        assertEquals("UNLINKED", AnrExitLinks.associate(history(), records).associationStatus)
    }

    @Test fun acceptsFractionalSecondsAndColonOffsetInArtHeader() {
        val records = AnrExitLinks.remember(emptySet(), signal())
        val report = history("Subject: input\n" + header.replace(".880710086+0800", ".880+08:00"))
        assertEquals(eventId, AnrExitLinks.associate(report, records).eventId)
    }
}

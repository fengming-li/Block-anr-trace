package com.anr.trace.anr

import com.anr.trace.SingleEventReport
import com.anr.trace.asReport
import com.anr.trace.report.HistoricalReportWriter
import com.anr.trace.utils.fromLocalJson
import com.anr.trace.utils.toJson
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class HistoricalAnrReportTest {
    @Test fun tracePreservesArtLocksAndUtf8AndClosesStream() {
        val text = "\"main\" tid=1 Blocked\nwaiting to lock <0x123> held by thread 97\n中文\n"
        var closed = false
        val input = object : ByteArrayInputStream(text.toByteArray()) {
            override fun close() { closed = true; super.close() }
        }
        val result = HistoricalTraceReader.read(1024) { input }
        assertEquals("COMPLETE", result.status)
        assertEquals(text, result.text)
        assertEquals(text.toByteArray().size, result.capturedBytes)
        assertTrue(closed)
        assertTrue(result.isFinal)
    }

    @Test fun exactLimitIsCompleteButExtraByteIsTruncated() {
        val exact = HistoricalTraceReader.read(4) { "abcd".byteInputStream() }
        val longer = HistoricalTraceReader.read(4) { "abcdef".byteInputStream() }
        assertEquals("COMPLETE", exact.status)
        assertEquals("TRUNCATED", longer.status)
        assertEquals("abcd", longer.text)
        assertEquals(4, longer.capturedBytes)
        assertTrue(longer.isFinal)
    }

    @Test fun oversizedTraceReadsOnlyLimitPlusLookahead() {
        var readCount = 0
        val result = HistoricalTraceReader.read(8) {
            object : InputStream() { override fun read(): Int { readCount++; return 65 } }
        }
        assertEquals("TRUNCATED", result.status)
        assertEquals(9, readCount)
        assertEquals("AAAAAAAA", result.text)
    }

    @Test fun missingAndEmptyTraceRemainRetryable() {
        for (result in listOf(
            HistoricalTraceReader.read(8) { null },
            HistoricalTraceReader.read(8) { ByteArrayInputStream(byteArrayOf()) },
        )) {
            assertEquals("UNAVAILABLE", result.status)
            assertFalse(result.isFinal)
            assertNull(result.text)
        }
    }

    @Test fun readFailurePreservesPartialTraceAndClosesStream() {
        var closed = false
        var reads = 0
        val result = HistoricalTraceReader.read(10) {
            object : InputStream() {
                override fun read(): Int = throw IOException("read failed")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (reads++ > 0) throw IOException("read failed")
                    b[off] = 65
                    return 1
                }
                override fun close() { closed = true }
            }
        }
        assertEquals("ERROR", result.status)
        assertEquals("A", result.text)
        assertEquals("IOException", result.error)
        assertFalse(result.isFinal)
        assertTrue(closed)
    }

    @Test fun openDeniedDoesNotPretendToHaveTrace() {
        val result = HistoricalTraceReader.read(100) { throw SecurityException() }
        assertEquals("ERROR", result.status)
        assertNull(result.text)
        assertFalse(result.isFinal)
    }

    @Test fun stoppingHistoryClosesStreamWithoutInterruptingStorageThread() {
        var cancelled = false
        var closed = false
        val result = HistoricalTraceReader.read(100, cancelled = { cancelled }) {
            object : ByteArrayInputStream("abc".toByteArray()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    cancelled = true
                    return super.read(b, off, 1)
                }
                override fun close() {
                    closed = true
                    super.close()
                }
            }
        }
        assertTrue(closed)
        assertFalse(result.isFinal)
        assertNull(result.text)
        assertFalse(Thread.currentThread().isInterrupted)
    }

    @Test fun interruptionClosesInputAndKeepsInterruptFlag() {
        var closed = false
        try {
            Thread.currentThread().interrupt()
            val result = HistoricalTraceReader.read(100) {
                object : ByteArrayInputStream("abc".toByteArray()) {
                    override fun close() { closed = true }
                }
            }
            assertEquals("ERROR", result.status)
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(closed)
        } finally { Thread.interrupted() }
    }

    @Test fun legacyAvailableLoadAndDescriptionAreIgnoredWithoutLosingExitDetails() {
        checkLegacyReport("""{"status":"AVAILABLE","load1":11.81,"load5":9.91,"load15":9.16}""")
    }

    @Test fun legacyUnavailableLoadIsOmittedInsteadOfReportedAsZero() {
        checkLegacyReport("""{"status":"UNAVAILABLE","error":"FileNotFoundException"}""")
    }

    private fun checkLegacyReport(load: String) {
        val original = report("original trace").asReport().toJson()
        val legacy = JsonParser.parseString(original).asJsonObject
        legacy.addProperty("collectorType", "debug")
        legacy.add("systemLoad", JsonParser.parseString(load))
        legacy.getAsJsonObject("exitInfo").apply {
            addProperty("description", "old timeout")
            addProperty("reason", 6)
            addProperty("status", 0)
            addProperty("rssKb", 729593)
        }
        val restored = requireNotNull(legacy.toString().fromLocalJson<SingleEventReport>())
        assertEquals(JsonParser.parseString(original), JsonParser.parseString(restored.toJson()))
    }

    @Test fun identityIsStableAndDoesNotConfuseReusedPidOrOtherProcess() {
        val id = HistoricalAnrIdentity.of("app", 42, 1000, 6)
        assertEquals(id, HistoricalAnrIdentity.of("app", 42, 1000, 6))
        assertNotEquals(id, HistoricalAnrIdentity.of("app", 42, 2000, 6))
        assertNotEquals(id, HistoricalAnrIdentity.of("app", 42, 1000, 5))
        assertNotEquals(id, HistoricalAnrIdentity.of("app:worker", 42, 1000, 6))
    }

    @Test fun fileRoundTripsTraceAndSeparatesExitTimeFromCollectionTime() {
        val directory = Files.createTempDirectory("historical-anr").toFile()
        try {
            val report = report("waiting to lock <0x12> held by thread 97\n\"main\"\\test")
            val file = HistoricalReportWriter.write(directory, report)
            val json = JsonParser.parseString(file.readText()).asJsonObject
            assertEquals(report.trace.text, json.getAsJsonObject("trace").get("text").asString)
            val descriptor = json.getAsJsonArray("events").single().asJsonObject
            assertEquals("UNLINKED", descriptor.get("associationStatus").asString)
            assertEquals(report.exitId, descriptor.get("eventId").asString)
            assertEquals("EXIT_INFO", descriptor.get("confirmSource").asString)
            assertFalse(descriptor.has("foreground"))
            assertFalse(descriptor.has("messageId"))
            assertEquals("ANR_EXIT", json.get("reportKind").asString)
            assertEquals(3000L, json.get("createdWallTime").asLong)
            assertFalse(json.has("type"))
            val meta = json.getAsJsonObject("meta")
            assertEquals("unknown", meta["buildType"].asString)
            assertEquals("unknown", meta["versionName"].asString)
            assertEquals(0L, meta["versionCode"].asLong)
            assertFalse(json.has("collectorType"))
            val exitInfo = json.getAsJsonObject("exitInfo")
            assertEquals(42, exitInfo["pid"].asInt)
            assertEquals(1000L, exitInfo["timestamp"].asLong)
            assertEquals(100, exitInfo["importance"].asInt)
            assertEquals(606179L, exitInfo["pssKb"].asLong)
            assertEquals(200L, json.get("collectedUptime").asLong)
            assertFalse(json.has("systemLoad"))
            assertEquals(setOf("pid", "timestamp", "importance", "pssKb"),
                exitInfo.keySet())
            assertEquals(1, directory.listFiles()!!.size)
            assertEquals("ANR_EXIT-${report.exitId}.json", file.name)
            // 相同历史退出重试只替换同名报告，不生成重复文件。
            HistoricalReportWriter.write(directory, report.copy(trace = report.trace.copy(text = "retry")))
            assertEquals(1, directory.listFiles()!!.size)
            assertEquals("retry", JsonParser.parseString(file.readText()).asJsonObject
                .getAsJsonObject("trace").get("text").asString)
        } finally { directory.deleteRecursively() }
    }

    @Test fun failedWriteDoesNotDamagePublishedReport() {
        val directory = Files.createTempDirectory("historical-anr-failure").toFile()
        try {
            val file = HistoricalReportWriter.write(directory, report("original"))
            val pending = java.io.File(directory, "${file.name}.pending")
            pending.mkdir()
            assertThrows(Exception::class.java) { HistoricalReportWriter.write(directory, report("replacement")) }
            assertEquals("original", JsonParser.parseString(file.readText()).asJsonObject
                .getAsJsonObject("trace").get("text").asString)
        } finally { directory.deleteRecursively() }
    }

    @Test fun legacyExitSurvivesIncompleteRetryUntilLinkedReportIsPublished() {
        val directory = Files.createTempDirectory("historical-anr-legacy").toFile()
        try {
            val original = report("original ART trace")
            val legacy = directory.resolve("ANR-EXIT-SystemInfo-${original.exitId}.json")
            assertTrue(HistoricalReportWriter.write(directory, original).renameTo(legacy))
            val retry = original.copy(trace = HistoricalTrace("UNAVAILABLE", maxBytes = 1024))
            assertEquals(legacy, HistoricalReportWriter.write(directory, retry))
            val linked = original.copy(eventId = "linked", associationStatus = "MATCHED_ART_TIME")
            val saved = HistoricalReportWriter.write(directory, linked)
            assertEquals("ANR_EXIT-linked.json", saved.name)
            assertEquals(listOf(saved), directory.listFiles()!!.toList())
        } finally { directory.deleteRecursively() }
    }

    @Test fun unavailableRetryDoesNotReplacePreviouslySavedTrace() {
        val directory = Files.createTempDirectory("historical-anr-retry").toFile()
        try {
            val original = report("original ART trace")
            val file = HistoricalReportWriter.write(directory, original)
            HistoricalReportWriter.write(directory,
                original.copy(trace = HistoricalTrace("UNAVAILABLE", maxBytes = 1024)))
            val trace = JsonParser.parseString(file.readText()).asJsonObject.getAsJsonObject("trace")
            assertEquals("COMPLETE", trace.get("status").asString)
            assertEquals("original ART trace", trace.get("text").asString)
        } finally { directory.deleteRecursively() }
    }

    private fun report(text: String) = HistoricalAnrReport(
        HistoricalAnrIdentity.of("app", 42, 1000, 6), "app", 3000, 200,
        HistoricalExitDetails(42, 1000, 100, 606179),
        HistoricalTrace("COMPLETE", text, text.toByteArray().size, 1024),
    )
}

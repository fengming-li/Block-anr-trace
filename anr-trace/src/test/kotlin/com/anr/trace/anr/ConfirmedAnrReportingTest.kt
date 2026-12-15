package com.anr.trace.anr

import com.anr.trace.AnrEvent
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.anr.trace.SystemAnrInfo
import com.anr.trace.report.CurrentAnrReportWriter
import com.google.gson.JsonParser
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ConfirmedAnrReportingTest {
    private val event = AnrEvent("test-event", "app", AnrState.ANR, ConfirmSource.SIGQUIT_QUEUE_BLOCKED)
    private fun info(status: String = "PENDING", text: String? = null) =
        SystemAnrInfo(status, 1000, 100, 42, longMsg = text)

    @Test fun availableInfoSavesImmediatelyWithoutWaitingAndClosesBlockOnce() {
        val calls = mutableListOf<String>()
        reportConfirmedAnr(event, info("AVAILABLE", "Load: 1 / 2 / 3"), 1000, 500,
            { true }, { 100 }, { fail("Must not sleep") }, { error("Must not query again") },
            { report, completed ->
                calls.add("save")
                assertTrue(completed)
                assertEquals("Load: 1 / 2 / 3", report.systemAnrInfo!!.longMsg)
                assertTrue(report.snapshots.isEmpty())
            }, { calls.add("block") })
        assertEquals(listOf("save", "block"), calls)
    }

    @Test fun pendingInfoIsSavedBeforePollingAndSameEventIsUpdatedOnce() {
        var time = 100L
        val calls = mutableListOf<String>()
        val reports = mutableListOf<Pair<AnrEvent, Boolean>>()
        var reads = 0
        reportConfirmedAnr(event, info(), 1000, 200, { true }, { time },
            { calls.add("sleep"); time += it },
            { if (++reads == 2) info("AVAILABLE", "CPU usage: 155%") else info() },
            { report, done -> calls.add("save"); reports.add(report to done) },
            { calls.add("block") })
        assertEquals(listOf("save", "block", "sleep", "sleep", "save"), calls)
        assertEquals(listOf(false, true), reports.map { it.second })
        assertEquals(listOf("test-event", "test-event"), reports.map { it.first.eventId })
        assertEquals("AVAILABLE", reports.last().first.systemAnrInfo!!.status)
    }

    @Test fun deadlineBoundsPollingAndLeavesExplicitTimeout() {
        var time = 100L
        val sleeps = mutableListOf<Long>()
        val results = mutableListOf<SystemAnrInfo>()
        reportConfirmedAnr(event, info(), 650, 500, { true }, { time },
            { sleeps.add(it); time += it }, { info("ERROR").copy(error = "SecurityException") },
            { report, _ -> results.add(report.systemAnrInfo!!) }, {})
        assertEquals(listOf(500L, 50L), sleeps)
        assertEquals("TIMED_OUT", results.last().status)
        assertEquals("SecurityException", results.last().error)
        assertNull(results.last().longMsg)
    }

    @Test fun expiredDeadlineDoesNotExtendConfirmationWindow() {
        val results = mutableListOf<String>()
        reportConfirmedAnr(event, info(), 100, 500, { true }, { 200 },
            { fail("Must not extend window") }, { error("Must not read") },
            { report, _ -> results.add(report.systemAnrInfo!!.status) }, {})
        assertEquals(listOf("PENDING", "TIMED_OUT"), results)
    }

    @Test fun stoppingDuringWaitRetainsInitialFileButDoesNotPublishLateResult() {
        var running = true
        var saves = 0
        reportConfirmedAnr(event, info(), 1000, 500, { running }, { 100 },
            { running = false }, { error("Stopped collector must not query") },
            { _, done -> saves++; assertFalse(done) }, {})
        assertEquals(1, saves)
    }

    @Test fun alreadyStoppedDoesNotCreateReportOrCloseBlock() {
        reportConfirmedAnr(event, info(), 1000, 500, { false }, { 100 },
            { fail("Stopped") }, { error("Stopped") }, { _, _ -> fail("Stopped") }, { fail("Stopped") })
    }

    @Test fun nonPositiveIntervalCannotSpinWithoutAdvancingTime() {
        var time = 0L
        val sleeps = mutableListOf<Long>()
        reportConfirmedAnr(event, info(), 2, 0, { true }, { time },
            { sleeps.add(it); time += it }, { info() }, { _, _ -> }, {})
        assertEquals(listOf(1L, 1L), sleeps)
    }

    @Test fun interruptedWaitLeavesInitialReportAndPropagatesCancellation() {
        var saves = 0
        assertThrows(InterruptedException::class.java) {
            reportConfirmedAnr(event, info(), 1000, 500, { true }, { 100 },
                { throw InterruptedException() }, { error("Interrupted") },
                { _, _ -> saves++ }, {})
        }
        assertEquals(1, saves)
    }

    @Test fun currentFileExistsBeforeSystemInfoArrivesAndIsAtomicallyUpdated() {
        val directory = Files.createTempDirectory("current-anr").toFile()
        try {
            var time = 100L
            var notices = 0
            val text = "Reason: executing service\nLoad: 11.81 / 9.91 / 9.16\n\"main\""
            reportConfirmedAnr(event, info(), 1000, 500, { true }, { time },
                {
                    val file = directory.listFiles()!!.single()
                    assertEquals("ANR-CPU-Info-test-event.json", file.name)
                    assertEquals("PENDING", JsonParser.parseString(file.readText()).asJsonObject
                        .getAsJsonObject("systemAnrInfo").get("status").asString)
                    time += it
                }, { info("AVAILABLE", text) },
                { report, completed -> CurrentAnrReportWriter.write(directory, report); if (completed) notices++ }, {})
            val file = directory.listFiles()!!.single()
            val json = JsonParser.parseString(file.readText()).asJsonObject
            assertEquals("ANR", json.get("reportKind").asString)
            assertEquals(event.createdWallTime, json.get("createdWallTime").asLong)
            assertEquals(event.eventId, json.getAsJsonArray("events").single().asJsonObject.get("eventId").asString)
            assertEquals(text, json.getAsJsonObject("systemAnrInfo").get("longMsg").asString)
            assertEquals(1, notices)
        } finally { directory.deleteRecursively() }
    }

    @Test fun failedAtomicUpdateKeepsEarlierReport() {
        val directory = Files.createTempDirectory("current-anr-failed").toFile()
        try {
            val file = CurrentAnrReportWriter.write(directory, event.copy(systemAnrInfo = info()))
            java.io.File(directory, "${file.name}.pending").mkdir()
            assertThrows(Exception::class.java) {
                CurrentAnrReportWriter.write(directory, event.copy(systemAnrInfo = info("AVAILABLE", "late")))
            }
            assertEquals("PENDING", JsonParser.parseString(file.readText()).asJsonObject
                .getAsJsonObject("systemAnrInfo").get("status").asString)
        } finally { directory.deleteRecursively() }
    }

    @Test fun transientInitialSaveFailureCanRecoverOnFinalUpdate() {
        val directory = Files.createTempDirectory("current-anr-retry").toFile()
        try {
            val pending = java.io.File(directory, "ANR-CPU-Info-test-event.json.pending").apply { mkdir() }
            var time = 100L
            val saved = mutableListOf<Boolean>()
            reportConfirmedAnr(event, info(), 1000, 500, { true }, { time },
                { pending.delete(); time += it }, { info("AVAILABLE", "late") },
                { report, _ -> saved.add(runCatching { CurrentAnrReportWriter.write(directory, report) }.isSuccess) }, {})
            assertEquals(listOf(false, true), saved)
            assertTrue(directory.listFiles()!!.single().name.endsWith(".json"))
        } finally { directory.deleteRecursively() }
    }
}

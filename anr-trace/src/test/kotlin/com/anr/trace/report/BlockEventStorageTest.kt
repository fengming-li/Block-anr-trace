package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitorConfig
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import com.google.gson.JsonParser
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class BlockEventStorageTest {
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
            assertTrue(blocks.enqueueForBatch(first))
            queue.submit { firstQueued.countDown() }
            assertTrue(firstQueued.await(5, TimeUnit.SECONDS))
            assertTrue(dir.listFiles()!!.isEmpty())
            assertTrue(blocks.enqueueImmediate(first.copy(
                eventId = "confirmed", confirmSource = ConfirmSource.SIGQUIT_QUEUE_BLOCKED,
            )))
            assertTrue(blocks.enqueueForBatch(first.copy(eventId = "last")))
            queue.close {
                blocks.flushOnClose()
                flushed.countDown()
            }
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            assertFalse(blocks.enqueueForBatch(first))
            assertEquals(3, written.size)
            assertTrue(written.first().contains("BLOCK-confirmed.json"))
            val files = dir.listFiles()!!
            assertEquals(3, files.size)
            val batches = files.filter { it.name.startsWith("BLOCK_BATCH-") }
            assertEquals(2, batches.size)
            assertEquals(setOf("first", "last"), batches.map { file ->
                val events = JsonParser.parseString(file.readText()).asJsonObject.getAsJsonArray("events")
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
            assertTrue(blocks.enqueueForBatch(first))
            assertTrue(blocks.enqueueForBatch(first.copy(eventId = "second")))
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

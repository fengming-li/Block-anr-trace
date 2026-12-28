package com.anr.trace.report

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class ExpiredReportCleanerTest {
    @Test
    fun `enqueue never opens directory on caller and worker deletes only expired files`() {
        val directory = Files.createTempDirectory("anr-expiry-").toFile()
        val now = 1_000_000_000_000L
        val age = 5_000L
        val old = directory.resolve("old.json").apply { writeText("old"); assertTrue(setLastModified(now - age - 1)) }
        val boundary = directory.resolve("boundary.json").apply { writeText("boundary"); assertTrue(setLastModified(now - age)) }
        val fresh = directory.resolve("fresh.json").apply { writeText("fresh"); assertTrue(setLastModified(now)) }
        val queue = EventStorageQueue()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val touched = AtomicBoolean(false)
        val caller = Thread.currentThread()
        var cleanupThread: Thread? = null
        try {
            queue.submit { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val cleaner = ExpiredReportCleaner(queue, directory = {
                cleanupThread = Thread.currentThread()
                touched.set(true)
                directory
            }, wallTimeMillis = { now })
            assertTrue(cleaner.enqueue(age))
            assertFalse(touched.get())
            assertTrue(old.exists())
            queue.submit { done.countDown() }
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertNotSame(caller, cleanupThread)
            assertEquals("anr-event-storage", cleanupThread?.name)
            assertFalse(old.exists())
            assertTrue(boundary.exists())
            assertTrue(fresh.exists())
        } finally {
            release.countDown()
            val closed = CountDownLatch(1)
            queue.close { closed.countDown() }
            closed.await(5, TimeUnit.SECONDS)
            directory.deleteRecursively()
        }
    }

    @Test
    fun `directory failure is contained and subsequent writes still execute`() {
        val queue = EventStorageQueue()
        val written = CountDownLatch(1)
        try {
            val cleaner = ExpiredReportCleaner(queue, directory = { error("directory unavailable") })
            assertTrue(cleaner.enqueue(5_000L))
            queue.submit { written.countDown() }
            assertTrue(written.await(5, TimeUnit.SECONDS))
        } finally { queue.close {} }
    }

    @Test
    fun `closed queue rejects cleanup without accessing directory`() {
        val queue = EventStorageQueue()
        queue.close {}
        val cleaner = ExpiredReportCleaner(queue, directory = { fail("must not touch directory"); error("unreachable") })
        assertFalse(cleaner.enqueue(5_000L))
    }
}

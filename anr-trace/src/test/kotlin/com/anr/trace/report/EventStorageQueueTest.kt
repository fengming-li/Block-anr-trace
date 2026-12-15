package com.anr.trace.report

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class EventStorageQueueTest {
    @Test
    fun `submission returns while writer is busy and close drains accepted tasks in order`() {
        val queue = EventStorageQueue()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val order = ArrayList<String>()
        var threadName = ""
        try {
            assertTrue(queue.submit {
                threadName = Thread.currentThread().name
                writerEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
                order.add("first")
            })
            assertTrue(writerEntered.await(5, TimeUnit.SECONDS))
            assertTrue(queue.submit { order.add("confirmed") })
            queue.close { order.add("flush"); finished.countDown() }
            assertFalse(queue.submit { order.add("rejected") })
            assertNull(queue.schedule(0) { order.add("rejected timer") })
            releaseWriter.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("first", "confirmed", "flush"), order)
            assertEquals("anr-event-storage", threadName)
        } finally {
            releaseWriter.countDown()
            queue.close {}
        }
    }

    @Test
    fun `scheduled flush uses writer thread and closing cancels distant timers`() {
        val queue = EventStorageQueue()
        val fired = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val distantFired = AtomicBoolean(false)
        var threadName = ""
        try {
            queue.schedule(0) { threadName = Thread.currentThread().name; fired.countDown() }
            assertTrue(fired.await(5, TimeUnit.SECONDS))
            val distant = queue.schedule(60_000) { distantFired.set(true) }
            queue.close { closed.countDown() }
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertEquals("anr-event-storage", threadName)
            assertTrue(requireNotNull(distant).isCancelled)
            assertFalse(distantFired.get())
        } finally {
            queue.close {}
        }
    }

    @Test
    fun `history yields to a block queued during the first trace`() {
        val queue = EventStorageQueue()
        val finished = CountDownLatch(1)
        val order = mutableListOf<String>()
        val threads = mutableSetOf<Thread>()
        try {
            queue.submitHistory(listOf(1, 2).iterator()) { id ->
                order.add("exit-$id")
                threads.add(Thread.currentThread())
                if (id == 1) {
                    queue.submit {
                        threads.add(Thread.currentThread())
                        order.add("block")
                    }
                } else {
                    finished.countDown()
                }
            }
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("exit-1", "block", "exit-2"), order)
            assertEquals("anr-event-storage", threads.single().name)
        } finally {
            queue.close {}
        }
    }

    @Test
    fun `close skips pending history without interrupting an accepted block or its flush`() {
        val queue = EventStorageQueue()
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val flushed = CountDownLatch(1)
        val order = mutableListOf<String>()
        try {
            queue.submitHistory(listOf(1, 2).iterator()) { id ->
                order.add("exit-$id")
                started.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            queue.submitHistory(listOf(3).iterator()) { order.add("exit-$it") }
            assertTrue(queue.submit { order.add("block") })
            queue.close {
                order.add("flush")
                flushed.countDown()
            }
            resume.countDown()
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("exit-1", "block", "flush"), order)
        } finally {
            resume.countDown()
            queue.close {}
        }
    }
}

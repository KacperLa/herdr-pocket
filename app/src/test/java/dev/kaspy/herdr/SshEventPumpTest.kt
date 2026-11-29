package dev.kaspy.herdr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SshEventPumpTest {
    private fun output(byte: Int) = SshSession.Event.Output(byteArrayOf(byte.toByte()))

    @Test fun entriesArriveInEmitOrderWithTheirTokens() = runBlocking {
        val pump = SshEventPump()
        assertTrue(pump.emit(7, output(1)))
        assertTrue(pump.emit(8, output(2)))
        assertTrue(pump.emit(9, output(3)))

        for ((expectedToken, expectedByte) in listOf(7L to 1, 8L to 2, 9L to 3)) {
            val entry = checkNotNull(pump.receive())
            assertEquals(expectedToken, entry.token)
            assertArrayEquals(byteArrayOf(expectedByte.toByte()), (entry.event as SshSession.Event.Output).bytes)
        }
        pump.shutdown()
        assertNull(pump.receive())
    }

    @Test fun secondEmitBlocksOnAFullBufferUntilReceiveFreesTheSlot() {
        val pump = SshEventPump(1)
        assertTrue(pump.emit(1, output(1)))

        val entered = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val outcome = arrayOfNulls<Boolean>(1)
        val producer = Thread {
            entered.countDown()
            outcome[0] = pump.emit(2, output(2))
            returned.countDown()
        }
        producer.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue("producer stays blocked while the only slot is full", producer.isAlive)
        assertFalse(returned.await(50, TimeUnit.MILLISECONDS))

        val first = runBlocking { pump.receive() }
        assertEquals(1L, checkNotNull(first).token)
        assertTrue(returned.await(5, TimeUnit.SECONDS))
        producer.join(5_000)
        assertFalse(producer.isAlive)
        assertTrue("producer's emit reports success", outcome[0] == true)

        val second = runBlocking { pump.receive() }
        assertEquals(2L, checkNotNull(second).token)
        pump.shutdown()
    }

    @Test fun shutdownReleasesAProducerAlreadyBlockedOnAFullBuffer() {
        val pump = SshEventPump(1)
        assertTrue(pump.emit(1, output(1)))

        val entered = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val outcome = arrayOfNulls<Boolean>(1)
        val producer = Thread {
            entered.countDown()
            outcome[0] = pump.emit(2, output(2))
            returned.countDown()
        }
        producer.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Parked in send with the only slot full: nothing frees it after this point.
            assertFalse("producer is blocked before shutdown", returned.await(50, TimeUnit.MILLISECONDS))

            pump.shutdown()
            assertTrue("shutdown releases the parked send", returned.await(5, TimeUnit.SECONDS))
            producer.join(5_000)
            assertFalse(producer.isAlive)
            assertTrue("producer's emit reports failure", outcome[0] == false)
            // Teardown aborts: no stale entry is left for a later receive.
            assertNull(runBlocking { pump.receive() })
        } finally {
            pump.shutdown()
            producer.join(5_000)
        }
    }

    @Test fun emitAfterShutdownReturnsFalse() {
        val pump = SshEventPump()
        pump.shutdown()
        pump.shutdown() // idempotent
        assertFalse(pump.emit(1, output(1)))
        assertNull(runBlocking { pump.receive() })
    }

    @Test fun burstLargerThanCapacityArrivesCompleteAndInOrder() = runBlocking {
        val count = 200
        val pump = SshEventPump(8)
        val collected = mutableListOf<SshEventPump.Entry>()
        // Drains before the teardown below, which drops whatever is still queued.
        val consumer = launch(Dispatchers.Default) {
            repeat(count) { collected.add(checkNotNull(pump.receive())) }
        }
        try {
            for (i in 0 until count) assertTrue("emit $i", pump.emit(i.toLong(), output(i)))
            withTimeout(5_000) { consumer.join() }
        } finally {
            pump.shutdown()
        }

        assertEquals(count, collected.size)
        assertEquals((0 until count).map { it.toLong() }, collected.map { it.token })
        assertEquals((0 until count).map { it.toByte() }, collected.map { (it.event as SshSession.Event.Output).bytes.single() })
    }

    @Test fun collectorYieldsSoQueuedWorkRunsDuringSustainedOutput() {
        // One thread stands in for the main Looper, and the collector refills every slot it empties,
        // so the queue never runs dry: without a yield the collector would hold the thread and the
        // callback queued below could not run. The loop is daemon so a regression fails the await
        // instead of hanging the suite.
        val looper = Executors.newSingleThreadExecutor { r -> Thread(r, "test-looper").apply { isDaemon = true } }
            .asCoroutineDispatcher()
        val pump = SshEventPump(capacity = 1)
        val scope = CoroutineScope(looper)
        val received = AtomicInteger()
        val callbackRan = CountDownLatch(1)
        assertTrue(pump.emit(0, output(0)))
        try {
            scope.launch {
                // Count-only limit: the time slice has its own test and could end this batch
                // after one entry on a loaded worker.
                pump.collect(SshDrainLimit(maxEntries = 2, maxNanos = Long.MAX_VALUE)) { entry ->
                    received.incrementAndGet()
                    pump.emit(entry.token, entry.event)
                }
            }
            scope.launch { callbackRan.countDown() }
            assertTrue("queued work runs while output is sustained", callbackRan.await(5, TimeUnit.SECONDS))
            assertTrue("output kept the collector busy", received.get() >= 2)
        } finally {
            pump.shutdown()
            looper.close()
        }
    }

    @Test fun batchEndsOnTheEntryCountOrTheTimeSlice() {
        val byCount = SshDrainLimit(maxEntries = 3, maxNanos = 1_000)
        assertFalse(byCount.exhausted(handled = 2, elapsedNanos = 0))
        assertTrue(byCount.exhausted(handled = 3, elapsedNanos = 0))

        val byTime = SshDrainLimit(maxEntries = 1_000, maxNanos = 8_000_000)
        assertFalse(byTime.exhausted(handled = 1, elapsedNanos = 7_999_999))
        assertTrue(byTime.exhausted(handled = 1, elapsedNanos = 8_000_000))
    }
}

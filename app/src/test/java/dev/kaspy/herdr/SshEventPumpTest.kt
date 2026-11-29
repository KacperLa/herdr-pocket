package dev.kaspy.herdr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SshEventPumpTest {
    private fun output(byte: Int) = SshSession.Event.Output(byteArrayOf(byte.toByte()))

    @Test fun entriesArriveInEmitOrderWithTheirTokens() = runBlocking {
        val pump = SshEventPump()
        assertTrue(pump.emit(7, output(1)))
        assertTrue(pump.emit(8, output(2)))
        assertTrue(pump.emit(9, output(3)))
        pump.close()

        for ((expectedToken, expectedByte) in listOf(7L to 1, 8L to 2, 9L to 3)) {
            val entry = checkNotNull(pump.receive())
            assertEquals(expectedToken, entry.token)
            assertArrayEquals(byteArrayOf(expectedByte.toByte()), (entry.event as SshSession.Event.Output).bytes)
        }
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
        pump.close()
    }

    @Test fun closeUnblocksAWaitingProducerAndStillDrainsBufferedEntries() {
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

        pump.close()
        assertTrue(returned.await(5, TimeUnit.SECONDS))
        producer.join(5_000)
        assertFalse(producer.isAlive)
        assertTrue("producer's emit reports failure", outcome[0] == false)

        val buffered = runBlocking { pump.receive() }
        assertEquals(1L, checkNotNull(buffered).token)
        assertNull(runBlocking { pump.receive() })
    }

    @Test fun emitAfterCloseReturnsFalse() {
        val pump = SshEventPump()
        pump.close()
        pump.close() // idempotent
        assertFalse(pump.emit(1, output(1)))
        assertNull(runBlocking { pump.receive() })
    }

    @Test fun burstLargerThanCapacityArrivesCompleteAndInOrder() = runBlocking {
        val count = 200
        val pump = SshEventPump(8)
        val collected = mutableListOf<SshEventPump.Entry>()
        val consumer = launch(Dispatchers.Default) {
            while (true) collected.add(pump.receive() ?: break)
        }
        for (i in 0 until count) assertTrue(pump.emit(i.toLong(), output(i)))
        pump.close()
        consumer.join()

        assertEquals(count, collected.size)
        assertEquals((0 until count).map { it.toLong() }, collected.map { it.token })
        assertEquals((0 until count).map { it.toByte() }, collected.map { (it.event as SshSession.Event.Output).bytes.single() })
    }
}

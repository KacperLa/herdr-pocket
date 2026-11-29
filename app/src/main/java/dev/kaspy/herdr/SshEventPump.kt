package dev.kaspy.herdr

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * Bounded FIFO handoff from SSH worker threads to the single main-thread collector.
 *
 * Producers block once [capacity] entries are queued. Backpressure is intentional: PTY output can
 * outrun a slow collector, and dropping or unbounded buffering would either corrupt the terminal or
 * grow memory without limit. A blocked [emit] returns false once the pump is shut down.
 */
internal class SshEventPump(capacity: Int = 32) {
    internal data class Entry(val token: Long, val event: SshSession.Event)

    private val channel = Channel<Entry>(capacity)

    /** SSH worker threads. Blocks while [capacity] entries are queued; false once shut down. */
    fun emit(token: Long, event: SshSession.Event): Boolean {
        val entry = Entry(token, event)
        val fast = channel.trySend(entry)
        if (fast.isSuccess) return true
        if (fast.isClosed) return false
        // Buffer full: park this worker thread until the collector takes an entry.
        return try {
            runBlocking { channel.send(entry) }
            true
        } catch (_: CancellationException) {
            // Only [shutdown] cancels the channel, and cancelling is what resumes a parked send.
            false
        } catch (_: InterruptedException) {
            // runBlocking turns a thread interrupt into InterruptedException; keep the flag set so
            // the interrupted SSH read loop can finish unwinding.
            Thread.currentThread().interrupt()
            false
        }
    }

    /** Suspends for the next entry in FIFO order; null once shut down. */
    suspend fun receive(): Entry? = channel.receiveCatching().getOrNull()

    /**
     * Collects until [shutdown], handing every entry to [onEntry] in FIFO order and yielding to the
     * caller's dispatcher after each batch bounded by [limit].
     *
     * The yield matters even though the queue is bounded: a producer refills a freed slot as fast as
     * this loop empties it, so one uninterrupted loop could hold the main thread and starve input,
     * drawing and Back. Re-posting behind the Looper's queued work gives those callbacks their turn
     * while entries stay in the pump and keep their order.
     */
    suspend fun collect(limit: SshDrainLimit = SshDrainLimit(), onEntry: (Entry) -> Unit) {
        while (true) {
            val startedAt = System.nanoTime()
            var handled = 0
            do {
                val entry = receive() ?: return
                onEntry(entry)
                handled++
            } while (!limit.exhausted(handled, System.nanoTime() - startedAt))
            yield()
        }
    }

    /**
     * Releases a blocked [emit] and makes later emits return false. Queued entries are dropped:
     * only teardown calls this, so aborting is what lets a parked worker thread finish.
     */
    fun shutdown() {
        channel.cancel()
    }
}

/**
 * Upper bound on one [SshEventPump.collect] batch: [maxEntries] handled entries or [maxNanos] of
 * wall time, whichever comes first.
 *
 * The entry count ends a batch even when events are cheap, and the time slice ends it when a few
 * events are expensive. A slice shorter than a frame keeps the Looper's other callbacks on time.
 */
internal class SshDrainLimit(val maxEntries: Int = 64, val maxNanos: Long = 8_000_000L) {
    init { require(maxEntries > 0 && maxNanos > 0) }

    /** True once a batch that handled [handled] entries in [elapsedNanos] must yield. */
    fun exhausted(handled: Int, elapsedNanos: Long): Boolean =
        handled >= maxEntries || elapsedNanos >= maxNanos
}

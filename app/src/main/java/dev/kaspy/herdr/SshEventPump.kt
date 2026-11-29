package dev.kaspy.herdr

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.runBlocking

/**
 * Bounded FIFO handoff from SSH worker threads to the single main-thread collector.
 *
 * Producers block once [capacity] entries are queued. Backpressure is intentional: PTY output can
 * outrun a slow collector, and dropping or unbounded buffering would either corrupt the terminal or
 * grow memory without limit. A blocked [emit] returns false when the pump is closed, so a worker can
 * stop without an exception.
 */
internal class SshEventPump(capacity: Int = 32) {
    internal data class Entry(val token: Long, val event: SshSession.Event)

    private val channel = Channel<Entry>(capacity)

    /** SSH worker threads. Blocks while [capacity] entries are queued; false once closed. */
    fun emit(token: Long, event: SshSession.Event): Boolean {
        val entry = Entry(token, event)
        val fast = channel.trySend(entry)
        if (fast.isSuccess) return true
        if (fast.isClosed) return false
        // Buffer full: park this worker thread until the collector takes an entry.
        return try {
            runBlocking { channel.send(entry) }
            true
        } catch (_: ClosedSendChannelException) {
            false
        }
    }

    /** Suspends for the next entry in order; null once closed and drained. */
    suspend fun receive(): Entry? = channel.receiveCatching().getOrNull()

    /** Releases blocked emitters; later emits return false. */
    fun close() {
        channel.close()
    }
}

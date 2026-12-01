package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class LiveAudioQueueTest {
    @Test fun interruptionInvalidatesInFlightClearsPendingAndDropsLateAudio() {
        val queue=LiveAudioQueue()
        val first=byteArrayOf(1,2)
        val pending=byteArrayOf(3,4)
        assertEquals(LiveAudioQueue.Offer.QUEUED,queue.offer(LiveVoiceProtocol.Event.Audio(first,1)))
        assertEquals(LiveAudioQueue.Offer.QUEUED,queue.offer(LiveVoiceProtocol.Event.Audio(pending,1)))
        val playing=queue.poll(0)!!
        assertTrue(queue.current(playing))
        queue.clear(2)
        assertFalse(queue.current(playing))
        assertArrayEquals(byteArrayOf(0,0),pending)
        assertNull(queue.poll(0))
        val late=byteArrayOf(5,6)
        assertEquals(LiveAudioQueue.Offer.STALE,queue.offer(LiveVoiceProtocol.Event.Audio(late,1)))
        assertArrayEquals(byteArrayOf(0,0),late)
        assertNull(queue.poll(0))
        val fresh=byteArrayOf(7,8)
        assertEquals(LiveAudioQueue.Offer.QUEUED,queue.offer(LiveVoiceProtocol.Event.Audio(fresh,2)))
        assertArrayEquals(fresh,queue.poll(0)!!.bytes)
    }
    @Test fun playbackStallKeepsNewestBoundedAudioAndCanResume() {
        val queue=LiveAudioQueue()
        val frames=(1..42).map {byteArrayOf(it.toByte(),0)}
        frames.forEachIndexed {i,pcm ->
            val result=queue.offer(LiveVoiceProtocol.Event.Audio(pcm,7))
            val expected=if(i<LiveAudioQueue.MAX_PACKETS) LiveAudioQueue.Offer.QUEUED
                else LiveAudioQueue.Offer.DROPPED_OLDEST
            assertEquals(expected,result)
        }
        val dropped=frames.size-LiveAudioQueue.MAX_PACKETS
        frames.take(dropped).forEach {assertArrayEquals(byteArrayOf(0,0),it)}
        for(i in dropped..frames.lastIndex) {
            val next=checkNotNull(queue.poll(0))
            assertTrue(queue.current(next))
            assertSame(frames[i],next.bytes)
        }
        assertNull(queue.poll(0))
        assertEquals(LiveAudioQueue.Offer.QUEUED,queue.offer(LiveVoiceProtocol.Event.Audio(byteArrayOf(99,0),7)))
        assertArrayEquals(byteArrayOf(99,0),queue.poll(0)?.bytes)
    }
}

package dev.kaspy.herdr

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** The reader and player use the same gate when touching the device and queue epochs. */
internal class LiveAudioQueue {
    enum class Offer { QUEUED, STALE, DROPPED_OLDEST }

    class Packet internal constructor(val bytes:ByteArray,internal val generation:Long)
    private val pending=ArrayBlockingQueue<Packet>(MAX_PACKETS)
    private var generation=0L
    private var latestRemoteEpoch:Long?=null

    @Synchronized fun offer(audio:LiveVoiceProtocol.Event.Audio):Offer {
        val newest=latestRemoteEpoch
        if(newest!=null && audio.epoch!=null && audio.epoch<newest) {
            audio.bytes.fill(0)
            return Offer.STALE // Delayed audio from an already cleared turn.
        }
        val packet=Packet(audio.bytes,generation)
        if(pending.offer(packet)) return Offer.QUEUED
        // Playback can briefly stop accepting audio during an Android route
        // switch. Prefer fresh audio over growing playback lag or closing the call.
        val discarded=pending.poll()
        discarded?.bytes?.fill(0)
        check(pending.offer(packet)) // Only one producer; the player can only free space.
        return if(discarded==null) Offer.QUEUED else Offer.DROPPED_OLDEST
    }
    fun poll(timeoutMs:Long)=pending.poll(timeoutMs,TimeUnit.MILLISECONDS)
    @Synchronized fun current(packet:Packet)=packet.generation==generation

    @Synchronized fun clear(remoteEpoch:Long?=null) {
        val newest=latestRemoteEpoch
        if(remoteEpoch!=null && (newest==null || remoteEpoch>newest)) latestRemoteEpoch=remoteEpoch
        generation++
        while(true) {val packet=pending.poll() ?: break;packet.bytes.fill(0)}
    }
    companion object { internal const val MAX_PACKETS=24 }
}

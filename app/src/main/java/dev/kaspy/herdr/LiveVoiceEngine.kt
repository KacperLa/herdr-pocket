package dev.kaspy.herdr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/** The owner must obtain foreground microphone access and close this engine as soon as its agent route ends. */
internal class LiveVoiceEngine(
    private val endpoint:String,
    bearer:String,
    context:Context,
    private val profile:LiveVoiceProfile,
    private val onState:(LiveVoiceState)->Unit,
    private val onError:(String)->Unit,
    private val onLevel:(Float)->Unit={},
    private val onEvent:(LiveVoiceProtocol.Event)->Unit={},
    private val onDiagnostic:(LiveDiagnostics.Event)->Unit={},
    private val onOutputs:(LiveVoiceOutputs)->Unit={},
    private val onWarning:(LiveVoiceProtocol.VoiceFault)->Unit={},
    private val trace:LiveTestTrace?=null,
):AutoCloseable {
    private val key=AtomicReference<String?>(bearer)
    private val started=AtomicBoolean()
    private val closed=AtomicBoolean()
    private val finishing=AtomicBoolean()
    private val ready=AtomicBoolean()
    private val state=AtomicReference<LiveVoiceState?>()
    private data class PendingReadback(val eventId:String,val acknowledgement:CompletableDeferred<LiveReadback.Delivery>)
    private val readbackPending=AtomicReference<PendingReadback?>()
    private val readbackGeneration=AtomicLong()
    private val socket=LiveVoiceSocket()
    private val chunks=LiveAudioQueue()
    private val audioGate=Any()
    private var actualOutputId:Int?=null // Serialized by audioGate.
    private val audioRoute=LiveVoiceAudioRoute(context,audioGate) {outputs ->
        if(ready.get() && !closed.get() && !finishing.get() && outputs.activeId!=actualOutputId)
            onDiagnostic(LiveDiagnostics.Event.LIVE_OUTPUT_CHANGED)
        actualOutputId=outputs.activeId
        onOutputs(outputs)
    }
    private val micGate=LiveVoiceMicGate()
    private val capture=AtomicReference<AudioRecord?>()
    private val playback=AtomicReference<AudioTrack?>()
    private val playing=AtomicBoolean()
    private val reader=AtomicReference<Thread?>()
    private val player=AtomicReference<Thread?>()
    private val microphone=AtomicReference<Thread?>()

    fun start() {
        if(!started.compareAndSet(false,true) || closed.get()) return
        update(LiveVoiceState.CONNECTING)
        reader.set(worker("pocket-live-socket",::receive))
    }

    private fun sendControl(message:String) {
        trace?.outbound(message)
        socket.text(message)
    }

    private fun receive() {
        try {
            val address=LiveVoiceProtocol.endpoint(endpoint) ?: throw Setup("Enter a valid secure Live WebSocket URL.")
            val token=key.getAndSet(null)?.takeIf {LiveVoiceProtocol.validCredential(profile,it)} ?: throw Setup("Check the Live Voice credential in Settings.")
            if(closed.get()) return
            socket.connect(address,token)
            sendControl(LiveVoiceProtocol.start(profile))
            var sessionStarted=false
            var lastPlaybackPressure:Long?=null
            val initialDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20)
            while(!closed.get()) {
                if(!sessionStarted && System.nanoTime()>initialDeadline) throw Setup("The Live endpoint did not start a session.")
                val message=socket.read() ?: run {
                    onDiagnostic(LiveDiagnostics.Event.LIVE_TRANSPORT_ENDED)
                    throw IOException()
                }
                trace?.inbound(message)
                when(val event=LiveVoiceProtocol.parse(message)) {
                    LiveVoiceProtocol.Event.Started -> {
                        if(sessionStarted) throw IOException()
                        sessionStarted=true
                        synchronized(audioGate) {
                            if(closed.get() || finishing.get()) return
                            audioRoute.start()
                            ready.set(true)
                        }
                        socket.startSessionHeartbeat()
                        update(LiveVoiceState.LISTENING)
                        if(!closed.get()) {
                            player.set(worker("pocket-live-playback",::play))
                            microphone.set(worker("pocket-live-microphone",::record))
                        }
                    }
                    is LiveVoiceProtocol.Event.Audio -> {
                        if(finishing.get()) event.bytes.fill(0)
                        else {
                            if(!sessionStarted) {
                                event.bytes.fill(0)
                                throw Setup("The Live endpoint sent audio before starting the session.")
                            }
                            val queued=synchronized(audioGate) {chunks.offer(event)}
                            if(queued==LiveAudioQueue.Offer.DROPPED_OLDEST) {
                                val now=System.nanoTime()
                                if(lastPlaybackPressure?.let {now-it<TimeUnit.SECONDS.toNanos(3)}!=true) {
                                    lastPlaybackPressure=now
                                    onDiagnostic(LiveDiagnostics.Event.LIVE_PLAYBACK_BACKPRESSURE)
                                }
                            }
                        }
                    }
                    is LiveVoiceProtocol.Event.ClearAudio -> if(sessionStarted) clearPlayback(event.epoch)
                    LiveVoiceProtocol.Event.Closed -> {
                        if(!finishing.get()) onDiagnostic(LiveDiagnostics.Event.LIVE_ENDPOINT_CLOSED)
                        return
                    }
                    is LiveVoiceProtocol.Event.ProgressAck ->
                        onDiagnostic(LiveDiagnostics.Event.PROGRESS_ACCEPTED)
                    is LiveVoiceProtocol.Event.OperationFault -> {
                        if(!event.fault.recoverable(profile,sessionStarted))
                            throw Setup("The Live endpoint reported a voice error.")
                        if(!finishing.get()) {
                            if(event.fault in listOf(LiveVoiceProtocol.VoiceFault.TRANSCRIPTION,
                                    LiveVoiceProtocol.VoiceFault.TRANSCRIPTION_SCHEMA)) onEvent(event)
                            onWarning(event.fault)
                        }
                    }
                    is LiveVoiceProtocol.Event.CommentaryAck ->
                        completeReadback(event.clientEventId,LiveReadback.Delivery.ACCEPTED)
                    is LiveVoiceProtocol.Event.CommandError -> {
                        if(event.clientEventId.startsWith(LiveVoiceProtocol.PROGRESS_EVENT_PREFIX)) {
                            onDiagnostic(LiveDiagnostics.Event.PROGRESS_REJECTED)
                            continue
                        }
                        if(!completeReadback(event.clientEventId,LiveReadback.Delivery.REJECTED) &&
                            !LiveVoiceProtocol.isAcknowledgedCommentary(event.clientEventId)) {
                            throw Setup("The endpoint rejected or interrupted the Live session. Check the service type, API key, and Live endpoint.")
                        }
                    }
                    LiveVoiceProtocol.Event.Error -> throw Setup("The endpoint rejected or interrupted the Live session. Check the service type, API key, and Live endpoint.")
                    is LiveVoiceProtocol.Event.InputTranscript, is LiveVoiceProtocol.Event.OutputTranscript,
                    is LiveVoiceProtocol.Event.MissingInput,
                    is LiveVoiceProtocol.Event.Delegation ->
                        if(sessionStarted && !finishing.get()) onEvent(event)
                    LiveVoiceProtocol.Event.Ignore -> Unit
                }
            }
        } catch(error:Setup) {
            if(!closed.get() && !finishing.get()) onDiagnostic(LiveDiagnostics.Event.LIVE_PROTOCOL_FAILURE)
            fail(error.message.orEmpty())
        } catch(error:Exception) {
            if(!closed.get() && !finishing.get()) onDiagnostic(when(error) {
                is SocketTimeoutException -> LiveDiagnostics.Event.LIVE_SOCKET_TIMEOUT
                is EOFException -> LiveDiagnostics.Event.LIVE_SOCKET_EOF
                is IOException -> LiveDiagnostics.Event.LIVE_SOCKET_FAILURE
                else -> LiveDiagnostics.Event.LIVE_RECEIVE_FAILURE
            })
            fail("The Live voice connection ended. Check the endpoint and network, then try again.")
        } finally { close() }
    }

    @SuppressLint("MissingPermission") // explicit UI permission gate; AudioRecord also enforces it
    private fun record() {
        var recorder:AudioRecord?=null
        var echo:AcousticEchoCanceler?=null
        val data=ByteArray(1920)
        val silence=ByteArray(data.size)
        try {
            if(closed.get()) return
            val rate=LiveVoiceProtocol.SAMPLE_RATE
            val minimum=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
            if(minimum<=0) throw IOException()
            val device=AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,rate,AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,maxOf(minimum,data.size*3))
            recorder=device
            capture.set(device)
            if(device.state!=AudioRecord.STATE_INITIALIZED) throw IOException()
            echo=runCatching {
                if(AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(device.audioSessionId)?.also {it.enabled=true}
                else null
            }.getOrNull()
            synchronized(audioGate) {
                if(closed.get() || finishing.get()) return
                device.startRecording()
                if(device.recordingState!=AudioRecord.RECORDSTATE_RECORDING) throw IOException()
            }
            while(!closed.get() && !finishing.get()) {
                val micSnapshot=micGate.snapshot()
                val count=device.read(data,0,data.size,AudioRecord.READ_BLOCKING)
                if(closed.get() || finishing.get()) return
                if(count<0) throw IOException()
                val pcm=count and -2
                if(pcm>0) {
                    // Decide inside the socket writer so queued frames cannot bypass a mute.
                    socket.textFrame {
                        if(closed.get() || finishing.get()) null
                        else {
                            val allowed=micGate.allowsAudio(micSnapshot)
                            if(!playing.get()) onLevel(if(allowed) level(data,pcm) else 0f)
                            trace?.audio(true,pcm)
                            LiveVoiceProtocol.audio(if(allowed) data else silence,pcm)
                        }
                    }
                    data.fill(0,0,count)
                }
            }
        } catch(_:Exception) {
            if(!closed.get() && !finishing.get()) onDiagnostic(LiveDiagnostics.Event.LIVE_CAPTURE_OR_WRITE_FAILURE)
            fail("Microphone capture or the voice connection stopped. Check microphone access and try again.")
        } finally {
            data.fill(0)
            runCatching {echo?.release()}
            runCatching {recorder?.stop()}
            capture.compareAndSet(recorder,null)
            runCatching {recorder?.release()}
        }
    }

    private fun play() {
        var track:AudioTrack?=null
        try {
            if(closed.get()) return
            val rate=LiveVoiceProtocol.SAMPLE_RATE
            val minimum=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
            if(minimum<=0) throw IOException()
            val format=AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            val attributes=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            val sink=AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(minimum,4800)).build()
            track=sink
            playback.set(sink)
            if(sink.state!=AudioTrack.STATE_INITIALIZED) throw IOException()
            synchronized(audioGate) {
                if(closed.get() || finishing.get()) return
                sink.play()
            }
            while(!closed.get() && !finishing.get()) {
                val packet=chunks.poll(150)
                if(packet==null) {
                    if(playing.getAndSet(false)) update(LiveVoiceState.LISTENING)
                    continue
                }
                val data=packet.bytes
                try {
                    var sent=0
                    while(!closed.get() && !finishing.get() && sent<data.size) {
                        val count=synchronized(audioGate) {
                            if(!chunks.current(packet) || closed.get() || finishing.get()) -1
                            else {
                                if(!playing.getAndSet(true)) update(LiveVoiceState.SPEAKING)
                                sink.write(data,sent,data.size-sent,AudioTrack.WRITE_NON_BLOCKING)
                                    .also {if(it<0) throw IOException()}
                            }
                        }
                        if(count==-1) break
                        if(count==0) Thread.sleep(8)
                        else {
                            if(sent==0) onLevel(level(data,data.size))
                            sent+=count
                        }
                    }
                } finally {data.fill(0)}
            }
        } catch(_:Exception) {
            if(!closed.get() && !finishing.get()) onDiagnostic(LiveDiagnostics.Event.LIVE_PLAYBACK_FAILURE)
            fail("Voice playback stopped. Check your audio output and try again.")
        } finally {
            runCatching {track?.pause()}
            runCatching {track?.flush()}
            playback.compareAndSet(track,null)
            runCatching {track?.release()}
        }
    }

    private fun level(data:ByteArray,size:Int):Float {
        var total=0.0
        var count=0
        for(i in 0 until size-1 step 8) {
            val value=((data[i].toInt() and 255) or (data[i+1].toInt() shl 8)).toShort().toDouble()/32768
            total+=value*value
            count++
        }
        return (sqrt(total/count.coerceAtLeast(1))*4).toFloat().coerceIn(0f,1f)
    }

    private fun worker(label:String,work:()->Unit)=Thread(work,label).apply {isDaemon=true;start()}

    private fun update(next:LiveVoiceState) {
        if(!closed.get() && !finishing.get() && state.getAndSet(next)!=next) onState(next)
    }

    private fun fail(message:String) {
        if(finishing.get()) return
        if(!closed.get()) onError(message)
        close()
    }

    fun readbackEpoch():Long=readbackGeneration.get()

    suspend fun appendReadback(id:String,text:String,epoch:Long):LiveReadback.Delivery =
        appendAcknowledgedCommentary(epoch) {eventId -> LiveVoiceProtocol.readback(profile,id,text,eventId)}

    // A cancellation is a terminal task update, not playback. Report it even after a barge-in.
    suspend fun appendCancellation(id:String):LiveReadback.Delivery =
        appendAcknowledgedCommentary(null) {eventId -> LiveVoiceProtocol.cancellation(id,eventId)}

    suspend fun appendEndedAfterToolRejection(id:String):LiveReadback.Delivery =
        appendAcknowledgedCommentary(null) {eventId -> LiveVoiceProtocol.endedAfterToolRejection(id,eventId)}

    suspend fun appendStopNotice(id:String,text:String):LiveReadback.Delivery =
        if(!supportsLiveStopNotices(profile)) LiveReadback.Delivery.REJECTED
        else appendAcknowledgedCommentary(null) {eventId -> LiveVoiceProtocol.stopNotice(id,text,eventId)}

    private suspend fun appendAcknowledgedCommentary(epoch:Long?,build:(String)->String?):LiveReadback.Delivery {
        fun interrupted()=(epoch!=null && epoch!=readbackEpoch()) || !ready.get() || closed.get() || finishing.get()
        if(interrupted()) return LiveReadback.Delivery.INTERRUPTED
        val eventId=LiveVoiceProtocol.ACKNOWLEDGED_COMMENTARY_PREFIX+java.util.UUID.randomUUID()
        val message=build(eventId) ?: return LiveReadback.Delivery.REJECTED
        val pending=PendingReadback(eventId,CompletableDeferred())
        if(!readbackPending.compareAndSet(null,pending)) return LiveReadback.Delivery.UNCONFIRMED
        try {
            if(interrupted()) return LiveReadback.Delivery.INTERRUPTED
            if(runCatching {sendControl(message)}.isFailure) return LiveReadback.Delivery.UNCONFIRMED
            return withTimeoutOrNull(5_000) {pending.acknowledgement.await()} ?: LiveReadback.Delivery.UNCONFIRMED
        } finally {readbackPending.compareAndSet(pending,null)}
    }

    private fun completeReadback(eventId:String,delivery:LiveReadback.Delivery):Boolean {
        val pending=readbackPending.get()?.takeIf {it.eventId==eventId} ?: return false
        return pending.acknowledgement.complete(delivery)
    }

    fun offerProgress(text:String,delegationId:String?) {
        if(profile!=LiveVoiceProfile.FOSS_LIVE || !ready.get() || closed.get() || finishing.get()) return
        val eventId=LiveVoiceProtocol.PROGRESS_EVENT_PREFIX+java.util.UUID.randomUUID()
        val message=LiveVoiceProtocol.progress(text,eventId,delegationId) ?: return
        // Log the attempt before the read thread can observe the ack.
        onDiagnostic(LiveDiagnostics.Event.PROGRESS_ATTEMPTED)
        if(runCatching {sendControl(message)}.isFailure)
            onDiagnostic(LiveDiagnostics.Event.PROGRESS_WRITE_FAILED)
    }

    fun commentary(id:String,text:String) {
        if(ready.get() && !closed.get() && !finishing.get()) {
            sendControl(LiveVoiceProtocol.commentary(id,text,"pocket-"+java.util.UUID.randomUUID()))
        } else throw IOException("Voice session is not active")
    }

    fun chooseOutput(id:Int?):Boolean = synchronized(audioGate) {
        if(!ready.get() || closed.get() || finishing.get()) return@synchronized false
        onDiagnostic(LiveDiagnostics.Event.LIVE_OUTPUT_SWITCH_REQUESTED)
        audioRoute.choose(id).also {changed ->
            if(!changed) onDiagnostic(LiveDiagnostics.Event.LIVE_OUTPUT_SWITCH_REJECTED)
        }
    }

    fun setMicMuted(muted:Boolean):Boolean {
        if(!ready.get() || closed.get() || finishing.get()) return false
        micGate.setMuted(muted)
        return true
    }

    /** User Stop can finalize briefly; stale route/background must use force-close instead. */
    fun finish() {
        if(!ready.get()) {close();return}
        if(closed.get() || !finishing.compareAndSet(false,true)) return
        stopAudio()
        microphone.get()?.interrupt()
        player.get()?.interrupt()
        worker("pocket-live-close") {runCatching {sendControl("{\"type\":\"session.close\"}")}}
        worker("pocket-live-close-timeout") {
            Thread.sleep(2000)
            close()
        }
    }

    private fun clearPlayback(remoteEpoch:Long?) {
        readbackGeneration.incrementAndGet()
        synchronized(audioGate) {
            chunks.clear(remoteEpoch)
            playback.get()?.let {
                runCatching {it.pause();it.flush();if(!closed.get() && !finishing.get()) it.play()}
            }
            playing.set(false)
            onLevel(0f)
            update(LiveVoiceState.LISTENING)
        }
    }

    private fun stopAudio() {
        synchronized(audioGate) {
            runCatching {capture.get()?.stop()}
            runCatching {playback.get()?.pause()}
            runCatching {playback.get()?.flush()}
            audioRoute.end()
        }
    }

    override fun close() {
        if(!closed.compareAndSet(false,true)) return
        readbackGeneration.incrementAndGet()
        readbackPending.getAndSet(null)?.acknowledgement?.complete(LiveReadback.Delivery.UNCONFIRMED)
        key.set(null)
        socket.close()
        stopAudio()
        reader.get()?.interrupt()
        microphone.get()?.interrupt()
        player.get()?.interrupt()
        chunks.clear()
        onState(LiveVoiceState.STOPPED)
    }

    private class Setup(message:String):IOException(message)
}

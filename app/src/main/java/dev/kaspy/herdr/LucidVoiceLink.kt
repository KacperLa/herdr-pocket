package dev.kaspy.herdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/** Main-thread bridge between the native chat writer and the active voice delegation. */
internal class LucidVoiceLink(
    private val confirmationTimeoutMs:Long=15_000,
    private val stopTimeoutMs:Long=10_000,
) {
    companion object { const val APPROVAL_PROGRESS="The agent is waiting for approval in Lucid chat." }
    class TurnStopped:CancellationException("Lucid stopped the voice turn")
    enum class StopOutcome { STOPPED, NO_ACTIVE_TURN, UNCONFIRMED }
    private class Stop(val id:String,val turnSeq:Long) {
        var accepted=false
        var cancelled=false
        val done=CompletableDeferred<StopOutcome>()

        fun finishIfConfirmed() {
            if(accepted && cancelled) done.complete(StopOutcome.STOPPED)
        }
    }
    private class Turn(val id:String,val prompt:String,val epoch:Long,val progress:(String)->Unit) {
        var ack=false
        var user=false
        var seq=0L
        val reply=StringBuilder()
        val confirmed=CompletableDeferred<Boolean>()
        val done=CompletableDeferred<String?>()
    }

    data class Completion(val text:String,val epoch:Long)
    private var instance:String?=null
    private var sender:((String,String)->Boolean)?=null
    private var stopSender:((String,Long)->Boolean)?=null
    private var pendingStop:Stop?=null
    private var turn:Turn?=null
    private var epoch=0L
    var available by mutableStateOf(false)
        private set

    fun bind(instance:String,stop:((String,Long)->Boolean)?=null,send:(String,String)->Boolean) {
        unbind()
        if(instance.isBlank()) return
        this.instance=instance
        sender=send
        stopSender=stop
        available=true
    }

    fun unbind() {
        available=false
        instance=null
        sender=null
        stopSender=null
        invalidate()
    }

    private fun invalidate() {
        epoch++
        pendingStop?.done?.complete(StopOutcome.UNCONFIRMED)
        turn?.let {
            it.confirmed.complete(false)
            it.done.complete(null)
        }
        turn=null
    }

    fun isCurrent(completion:Completion)=available && completion.epoch==epoch

    suspend fun submit(prompt:String,onProgress:(String)->Unit):Completion? {
        val send=sender ?: return null
        if(turn!=null || !LucidVoicePrompt.valid(prompt)) return null
        val active=Turn(UUID.randomUUID().toString(),prompt,++epoch,onProgress)
        turn=active
        try {
            if(!send(active.id,prompt)) return null
            if(!withTimeout(confirmationTimeoutMs) {active.confirmed.await()}) return null
            // Once confirmed, await the actual turn outcome (even while awaiting permission).
            val reply=active.done.await() ?: return null
            return Completion(reply,active.epoch).takeIf(::isCurrent)
        } finally {
            if(turn===active) turn=null
        }
    }

    suspend fun stopVoiceTurn():StopOutcome {
        val send=stopSender ?: return StopOutcome.NO_ACTIVE_TURN
        val active=turn ?: return StopOutcome.NO_ACTIVE_TURN
        val confirmed=withTimeoutOrNull(confirmationTimeoutMs) {active.confirmed.await()}==true
        if(!confirmed || turn!==active || active.seq<=0 || active.done.isCompleted)
            return StopOutcome.NO_ACTIVE_TURN
        if(pendingStop!=null) return StopOutcome.UNCONFIRMED
        val stop=Stop(UUID.randomUUID().toString(),active.seq)
        pendingStop=stop
        try {
            if(!send(stop.id,stop.turnSeq)) return StopOutcome.UNCONFIRMED
            return withTimeoutOrNull(stopTimeoutMs) {stop.done.await()} ?: StopOutcome.UNCONFIRMED
        } finally {
            if(pendingStop===stop) pendingStop=null
        }
    }

    fun event(row:JSONObject) {
        if(!available) return
        val active=turn
        when(row.optString("type")) {
            "ack" -> {
                val id=row.optString("id")
                if(active!=null && id==active.id) {
                    if(row.optBoolean("ok")) active.ack=true else invalidate()
                }
                pendingStop?.takeIf {it.id==id}?.let {stop ->
                    if(row.optBoolean("ok")) {
                        stop.accepted=true
                        stop.finishIfConfirmed()
                    } else stop.done.complete(StopOutcome.UNCONFIRMED)
                }
            }
            "user" -> {
                if(active!=null && active.ack && !active.user &&
                    row.optString("id")==active.id && row.optString("text")==active.prompt) {
                    active.user=true
                    active.seq=row.optLong("seq")
                    active.confirmed.complete(true)
                } else invalidate()
            }
            "text" -> if(active?.user==true) {
                val text=lucidSafeDisplay(row.optString("text"),48000)
                active.reply.append(text)
                if(active.reply.length>48000) invalidate()
            }
            "progress" -> if(active?.user==true) {
                val text=lucidSafeDisplay(row.optString("title"),400).trim()
                if(text.isNotEmpty()) active.progress(text)
            }
            "plan" -> if(active?.user==true) {
                val entries=row.optJSONArray("entries")
                val text=(0 until (entries?.length() ?: 0).coerceAtMost(6)).mapNotNull {index ->
                    entries?.optJSONObject(index)?.optString("text")?.let {lucidSafeDisplay(it,180).trim()}?.takeIf(String::isNotEmpty)
                }.joinToString("; ")
                if(text.isNotEmpty()) active.progress(text)
            }
            "permission" -> if(active?.user==true) active.progress(APPROVAL_PROGRESS)
            "done" -> if(active!=null) {
                val reason=row.optString("reason")
                val pending=pendingStop?.takeIf {it.turnSeq==active.seq}
                if(active.ack && active.user && reason=="cancelled") {
                    active.done.completeExceptionally(TurnStopped())
                    pending?.let {it.cancelled=true;it.finishIfConfirmed()}
                } else {
                    pending?.done?.complete(StopOutcome.UNCONFIRMED)
                    if(active.ack && active.user && reason=="end_turn" && active.reply.isNotBlank())
                        active.done.complete(active.reply.toString())
                    else invalidate()
                }
            }
        }
    }
}

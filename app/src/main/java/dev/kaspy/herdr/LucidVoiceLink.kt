package dev.kaspy.herdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/** Main-thread bridge between the native chat writer and the active voice delegation. */
internal class LucidVoiceLink(
    private val confirmationTimeoutMs:Long=15_000,
    private val stopTimeoutMs:Long=10_000,
) {
    companion object {
        const val APPROVAL_PROGRESS="The agent is waiting for approval in Lucid chat."
        const val STOPPING="Stopping…"
        const val STOP_REQUESTED="Stop requested. Lucid hasn’t confirmed the cancellation."
    }
    class TurnStopped:CancellationException("Lucid stopped the voice turn")
    private class Turn(val id:String,val prompt:String,val epoch:Long,val progress:(String)->Unit) {
        var ack=false
        var user=false
        var seq=0L
        val reply=StringBuilder()
        val confirmed=CompletableDeferred<Boolean>()
        val pendingRejections=mutableMapOf<String,Set<String>>()
        var toolRejected=false
        val done=CompletableDeferred<Completion?>()
        val finished=CompletableDeferred<Unit>()
        val stop=CompletableDeferred<Unit>()
        fun finish(result:Completion?) {
            done.complete(result)
            finished.complete(Unit)
        }
        fun cancel() {
            done.completeExceptionally(TurnStopped())
            finished.complete(Unit)
        }
    }

    // A null text on a verified completion means a terminal turn after a rejected tool,
    // not an unverified turn (which returns no Completion at all).
    data class Completion(val text:String?,val epoch:Long)
    private var instance:String?=null
    private var sender:((String,String)->Boolean)?=null
    private var turn:Turn?=null
    private var epoch=0L
    var available by mutableStateOf(false)
        private set

    fun bind(instance:String,send:(String,String)->Boolean) {
        unbind()
        if(instance.isBlank()) return
        this.instance=instance
        sender=send
        available=true
    }

    fun unbind() {
        available=false
        instance=null
        sender=null
        invalidate()
    }

    private fun invalidate() {
        epoch++
        turn?.let {
            it.confirmed.complete(false)
            it.finish(null)
        }
        turn=null
    }

    fun isCurrent(completion:Completion)=available && completion.epoch==epoch

    suspend fun submit(prompt:String,onProgress:(String)->Unit):Completion? =
        submit(prompt,{},onProgress)

    suspend fun submit(prompt:String,onConfirmed:()->Unit,onProgress:(String)->Unit):Completion? {
        val send=sender ?: return null
        if(turn!=null || !LucidVoicePrompt.valid(prompt)) return null
        val active=Turn(UUID.randomUUID().toString(),prompt,++epoch,onProgress)
        turn=active
        try {
            if(!send(active.id,prompt)) return null
            if(!withTimeout(confirmationTimeoutMs) {active.confirmed.await()}) return null
            onConfirmed()
            // Once confirmed, await the actual turn outcome (even while awaiting permission).
            return awaitOutcome(active)?.takeIf(::isCurrent)
        } finally {
            if(turn===active) turn=null
        }
    }

    /** A cancel for this verified turn was sent. [STOPPING] is spoken before the later outcome. */
    fun stopRequested(seq:Long) {
        val active=turn ?: return
        if(seq<=0 || !active.user || active.seq!=seq || active.stop.isCompleted) return
        active.progress(STOPPING)
        active.stop.complete(Unit)
    }

    private suspend fun awaitOutcome(active:Turn):Completion? {
        if(!active.finished.isCompleted && !active.stop.isCompleted) select {
            active.finished.onAwait {}
            active.stop.onAwait {}
        }
        if(active.stop.isCompleted && !active.done.isCompleted) {
            val confirmed=withTimeoutOrNull(stopTimeoutMs) {active.finished.await()}
            if(confirmed==null && !active.done.isCompleted) active.progress(STOP_REQUESTED)
        }
        return active.done.await()
    }

    fun event(row:JSONObject) {
        if(!available) return
        val active=turn?.takeUnless {it.done.isCompleted}
        when(row.optString("type")) {
            "ack" -> {
                val id=row.optString("id")
                if(active!=null && id==active.id) {
                    if(row.optBoolean("ok")) active.ack=true else invalidate()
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
            "permission" -> if(active?.user==true) {
                val id=row.optString("permissionId")
                val options=row.optJSONArray("options")
                val rejects=buildSet {
                    for(i in 0 until (options?.length() ?: 0)) {
                        val option=options?.optJSONObject(i) ?: continue
                        if(option.optString("kind") in setOf("reject_once","reject_always"))
                            option.optString("id").takeIf(String::isNotBlank)?.let(::add)
                    }
                }
                if(id.isNotBlank()) {
                    active.pendingRejections.remove(id)
                    if(rejects.isNotEmpty() && active.pendingRejections.size<64)
                        active.pendingRejections[id]=rejects
                }
                active.progress(APPROVAL_PROGRESS)
            }
            "permissionResolved" -> if(active?.user==true) {
                val rejects=active.pendingRejections.remove(row.optString("permissionId"))
                if(!row.optBoolean("cancelled") && rejects?.contains(row.optString("optionId"))==true)
                    active.toolRejected=true
            }
            "done" -> if(active!=null) {
                val reason=row.optString("reason")
                when {
                    !active.ack || !active.user -> invalidate()
                    reason=="cancelled" -> active.cancel()
                    reason=="end_turn" && active.reply.isNotBlank() ->
                        active.finish(Completion(active.reply.toString(),active.epoch))
                    active.toolRejected && reason in setOf("end_turn","agent_error","refusal","max_tokens","max_turn_requests") ->
                        active.finish(Completion(null,active.epoch))
                    else -> invalidate()
                }
            }
        }
    }
}

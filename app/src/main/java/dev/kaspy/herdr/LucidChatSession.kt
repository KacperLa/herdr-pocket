package dev.kaspy.herdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedInputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private enum class LucidPendingKind { PROMPT, DECISION, STOP }
private data class LucidPendingRequest(val kind:LucidPendingKind,val permissionId:String?=null)

/** Wire and turn state for the Lucid chat screen; UI reads it as Compose snapshot state. */
internal class LucidChatSession(
    val history:MutableList<JSONObject>,
    private val open:()->LucidTunnel,
    private val paneId:String,
    private val herdrSession:String?,
    private val voiceLink:LucidVoiceLink,
    private val scope:CoroutineScope,
    private val atBottom:()->Boolean,
    private val follow:(historyTruncated:Boolean)->Unit,
) {
    val permissions=mutableStateListOf<JSONObject>()
    var instance by mutableStateOf("")
        private set
    var ready by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var activeTurnSeq by mutableLongStateOf(0L)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var historyTruncated by mutableStateOf(false)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    private var after=0L
    private var closeTunnel:(()->Unit)?=null
    private var job:Job?=null
    private var connection by mutableStateOf<Channel<JSONObject>?>(null)
    private val pending=mutableStateMapOf<String,LucidPendingRequest>()

    val awaitingDecision get()=pending.values.any {it.kind==LucidPendingKind.DECISION}
    val awaitingStop get()=pending.values.any {it.kind==LucidPendingKind.STOP}
    val awaitingAck get()=pending.isNotEmpty()
    /** Stable per-connection identity for dictation tickets. */
    val connectionIdentity:Any? get()=connection

    fun close() {
        voiceLink.unbind()
        closeTunnel?.invoke()
        closeTunnel=null
        job?.cancel()
        job=null
        connection?.close()
        connection=null
        ready=false
        running=false
    }

    fun connect() {
        if(running) return
        val queue=Channel<JSONObject>(8)
        connection=queue
        status=null
        notice=null
        running=true
        job=scope.launch {
            var tunnel:LucidTunnel?=null
            try {
                // Acquire ownership within this coroutine even if the view is abandoned during SSH setup.
                withContext(Dispatchers.IO) { tunnel=open() }
                val live=tunnel ?: throw IOException()
                closeTunnel={live.close()}
                coroutineScope {
                    val hello=JSONObject().put("op","hello").put("version",3)
                        .put("paneId",paneId).put("herdrSession",herdrSession).put("instance",instance).put("after",after)
                    val writer=launch(Dispatchers.IO) {
                        fun write(row:JSONObject){live.output.write((row.toString()+"\n").toByteArray(Charsets.UTF_8));live.output.flush()}
                        write(hello)
                        while(true) write(queue.receiveCatching().getOrNull() ?: break)
                    }
                    var receivedHello=false
                    val handshakeTimer=launch {
                        delay(8000)
                        if(!receivedHello) live.close()
                    }
                    try {
                        val stream=BufferedInputStream(live.input)
                        while(true) {
                            val row=withContext(Dispatchers.IO) {readLucidChatRecord(stream)} ?: break
                            when(row.optString("type")) {
                                "hello" -> {
                                    check(row.optInt("version")==3)
                                    if(herdrSession!=null) check(row.opt("paneId")==paneId && row.opt("herdrSession")==herdrSession)
                                    receivedHello=true
                                    handshakeTimer.cancel()
                                    if(row.optBoolean("reset")) {
                                        history.clear()
                                        historyTruncated=false
                                    }
                                    instance=row.optString("instance")
                                    after=row.optLong("after")
                                    busy=row.optBoolean("busy")
                                    activeTurnSeq=row.optLong("activeTurnSeq",0)
                                    permissions.clear()
                                    if(row.optBoolean("truncated")) historyTruncated=true
                                }
                                "pendingPermission" -> {
                                    check(receivedHello && !ready)
                                    addLucidPermission(permissions,row)
                                }
                                "synced" -> {
                                    check(row.optLong("seq")==after)
                                    ready=true
                                    pending.clear()
                                    voiceLink.bind(instance) {id,text ->
                                        if(!ready || busy || permissions.isNotEmpty() || pending.isNotEmpty())
                                            false
                                        else queue.trySend(JSONObject().put("op","prompt").put("id",id)
                                            .put("instance",instance).put("text",text)).isSuccess.also {if(it) pending[id]=LucidPendingRequest(LucidPendingKind.PROMPT)}
                                    }
                                }
                                "ack" -> {
                                    voiceLink.event(row)
                                    val id=row.optString("id")
                                    val kind=pending[id]?.kind
                                    if(kind==LucidPendingKind.STOP) {
                                        if(!row.optBoolean("ok")) {
                                            pending.remove(id)
                                            if(row.optString("error")!="turn_not_active") notice="Lucid couldn’t request a stop."
                                        }
                                    } else if(kind!=null) {
                                        pending.remove(id)
                                        if(!row.optBoolean("ok")) notice="Lucid didn’t accept the request. Check the conversation before trying again."
                                    }
                                }
                                "error" -> {
                                    status=when(row.optString("error")) {
                                        "protocol_version" -> "Lucid and Pocket chat versions don’t match. Update both to the paired versions."
                                        "authentication_failed" -> "Lucid rejected this chat connection. Check the selected pane and host version."
                                        else -> "The host’s Lucid bridge rejected the connection."
                                    }
                                    break
                                }
                                else -> {
                                    val seq=row.optLong("seq")
                                    if(seq!=after+1) throw IOException("Lucid event sequence changed")
                                    after=seq
                                    when(row.optString("type")) {
                                        "permission" -> if(ready) addLucidPermission(permissions,row)
                                        "permissionResolved" -> if(ready) {
                                            val permissionId=row.optString("permissionId")
                                            removeLucidPermission(permissions,permissionId)
                                        }
                                        "user" -> if(ready) {
                                            busy=true
                                            activeTurnSeq=seq
                                        }
                                        "done" -> if(ready) {
                                            busy=false
                                            activeTurnSeq=0
                                            pending.keys.filter {pending[it]?.kind==LucidPendingKind.STOP}.forEach {pending.remove(it)}
                                        }
                                    }
                                    if(ready) voiceLink.event(row)
                                    val followNow=ready && atBottom()
                                    val historyRow=if(row.optString("type")=="permission")
                                        JSONObject().put("type","permission").put("seq",seq)
                                            .put("permissionId",row.optString("permissionId"))
                                    else row
                                    appendLucidHistory(history,historyRow)
                                    if(history.size>250) {
                                        history.removeAt(0)
                                        historyTruncated=true
                                    }
                                    while(history.count {it.optString("type")=="image"}>8) history.removeAt(history.indexOfFirst {it.optString("type")=="image"})
                                    if(followNow) follow(historyTruncated)
                                }
                            }
                        }
                        if(status==null) {
                            status=if(pending.isNotEmpty())
                                "Disconnected before confirmation. Reconnect and check the conversation before resending."
                            else "Disconnected. Reconnect to recover the conversation."
                        }
                    } finally {
                        ready=false
                        voiceLink.unbind()
                        handshakeTimer.cancel()
                        live.close()
                        writer.cancelAndJoin()
                    }
                }
            } catch(error:Exception) {
                if(error is kotlinx.coroutines.CancellationException) throw error
                status=if(pending.isNotEmpty())
                    "Disconnected before confirmation. Reconnect and check the conversation before resending."
                else "Couldn’t reach Lucid over SSH. Check that Lucid is running on the host."
            } finally {
                voiceLink.unbind()
                tunnel?.close()
                closeTunnel=null
                queue.close()
                ready=false
                pending.clear()
                job=null
                running=false
                connection=null
            }
        }
    }

    private fun send(op:String,id:String,payload:JSONObject):Boolean =
        ready && connection?.trySend(payload.put("op",op).put("id",id).put("instance",instance))?.isSuccess==true

    fun submitPrompt(text:String):Boolean {
        if(busy || text.isBlank() || pending.isNotEmpty() || permissions.isNotEmpty()) return false
        val request=UUID.randomUUID().toString()
        if(!send("prompt",request,JSONObject().put("text",text))) return false
        pending[request]=LucidPendingRequest(LucidPendingKind.PROMPT)
        return true
    }

    fun decide(permissionId:String,optionId:String?):Boolean {
        if(!ready || lucidPermission(permissions,permissionId)==null || awaitingDecision) return false
        val request=UUID.randomUUID().toString()
        val payload=JSONObject().put("permissionId",permissionId)
        if(optionId==null) payload.put("cancel",true) else payload.put("optionId",optionId)
        if(!send("permission",request,payload)) {
            notice="Couldn’t send your approval decision. Try again."
            return false
        }
        notice=null
        pending[request]=LucidPendingRequest(LucidPendingKind.DECISION,permissionId=permissionId)
        return true
    }

    fun requestStop() {
        if(!busy || activeTurnSeq<=0 || awaitingStop) return
        val id=UUID.randomUUID().toString()
        val seq=activeTurnSeq
        if(send("cancelTurn",id,JSONObject().put("turnSeq",seq))) {
            notice=null
            pending[id]=LucidPendingRequest(LucidPendingKind.STOP)
            // Voice says "Stopping…" now, then the confirmed or unconfirmed outcome.
            voiceLink.stopRequested(seq)
            scope.launch {
                delay(10_000)
                if(pending[id]!=null) {
                    pending.remove(id)
                    notice="Lucid hasn’t confirmed the turn stopped."
                }
            }
        } else notice="Couldn’t send the stop request. Try again."
    }
}

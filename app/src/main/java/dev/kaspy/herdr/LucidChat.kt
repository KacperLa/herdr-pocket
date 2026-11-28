package dev.kaspy.herdr

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import android.graphics.BitmapFactory
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.util.UUID
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal val lucidPaneId=Regex("[A-Za-z0-9]{1,40}:p[A-Za-z0-9]{1,40}")
internal data class LucidAdvertisement(val paneId:String,val label:String,val socketPath:String,val herdrSession:String?=null)
internal val lucidSocketName=Regex("pocket-[0-9a-f]{20}\\.sock")
internal val lucidIndexedSocketName=Regex("p2-([0-9a-f]{20})\\.sock")
internal fun lucidPaneIndex(session:String?,paneId:String):String? {
    if(!lucidPaneId.matches(paneId)) return null
    val scope=session ?: "default"
    if(TuiAgents.parseSession(scope)!=scope) return null
    val raw="lucid-pocket-v2\u0000$scope\u0000$paneId".toByteArray(Charsets.UTF_8)
    return java.security.MessageDigest.getInstance("SHA-256").digest(raw).take(10)
        .joinToString("") {it.toUByte().toString(16).padStart(2,'0')}
}
internal fun lucidIndexedSocketKey(path:String):String? =
    lucidIndexedSocketName.matchEntire(path.substringAfterLast('/'))?.groupValues?.get(1)

internal const val LUCID_DESCRIPTION_MAX_BYTES=1024

internal fun isLucidRegistrySocketName(name:String):Boolean =
    lucidSocketName.matches(name) || lucidIndexedSocketName.matches(name)

internal fun lucidSocketPath(home:String,name:String):String? {
    if(!isLucidRegistrySocketName(name) || !home.startsWith("/") || home.any(Char::isISOControl) ||
        home.trimEnd('/').split('/').any {it=="." || it==".."}) return null
    return "${home.trimEnd('/')}/.lucid-pocket/$name".takeIf {it.toByteArray(Charsets.UTF_8).size<=103}
}

internal fun parseLucidDescription(row:JSONObject,socketPath:String):LucidAdvertisement? {
    if(row.opt("version")!=1) return null
    val id=row.opt("paneId") as? String ?: return null
    val label=row.opt("label") as? String ?: return null
    if(!lucidPaneId.matches(id) || label.length>100) return null
    val session=if(row.has("herdrSession")) (row.opt("herdrSession") as? String)
        ?.takeIf {TuiAgents.parseSession(it)==it} ?: return null else null
    return LucidAdvertisement(id,lucidSafeDisplay(label,100).ifBlank {"Lucid ACP"},socketPath,session)
}

internal fun uniqueLucidAdvertisements(rows:List<LucidAdvertisement>):Map<String,LucidAdvertisement> =
    rows.groupBy {it.paneId}.mapNotNull {(_,v)->v.singleOrNull()}.associateBy {it.paneId}

internal fun lucidMatches(session:CoreSession,ads:Map<String,LucidAdvertisement>):Boolean =
    session.state=="live" && session.tuiLocation?.paneId?.let(ads::containsKey)==true

internal class LucidTunnel(val input:InputStream,val output:OutputStream,private val disconnect:()->Unit) : AutoCloseable {
    private val closed=java.util.concurrent.atomic.AtomicBoolean()
    override fun close() {if(closed.compareAndSet(false,true)) disconnect()}
}

internal fun readLucidRecord(input:InputStream,maxBytes:Int=410000):JSONObject? {
    val bytes=ByteArrayOutputStream()
    while(true) {
        val next=input.read()
        if(next==-1) return if(bytes.size()==0) null else throw IOException("Incomplete Lucid event")
        if(next==10) return JSONObject(bytes.toString("UTF-8"))
        if(bytes.size()>=maxBytes) throw IOException("Lucid event is too large")
        bytes.write(next)
    }
}

private fun JSONObject.events(name:String):List<JSONObject> {
    val rows=optJSONArray(name) ?: return emptyList()
    return (0 until rows.length().coerceAtMost(32)).mapNotNull {rows.optJSONObject(it)}
}

internal fun lucidSafeDisplay(text:String,max:Int=16000)=text.take(max).filterNot {
    (it.isISOControl() && it!='\n' && it!='\t') || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
}

@Composable
internal fun LucidChatScreen(open:()->LucidTunnel,paneId:String,herdrSession:String?,title:String,overlay:Boolean,voice:PocketLiveVoice,voiceLink:LucidVoiceLink,
    dictationAutoSend:Boolean,onBack:()->Unit,onDetails:()->Unit,
) {
    val scope=rememberCoroutineScope()
    val history=remember { mutableStateListOf<JSONObject>() }
    val permissions=remember { mutableStateMapOf<String,JSONObject>() }
    var body by remember {mutableStateOf("")}
    var instance by remember {mutableStateOf("")}
    var after by remember {mutableLongStateOf(0)}
    var busy by remember {mutableStateOf(false)}
    var pendingPrompt by remember {mutableStateOf<String?>(null)}
    var pendingDecision by remember {mutableStateOf<Pair<String,String>?>(null)}
    var ready by remember {mutableStateOf(false)}
    var status by remember {mutableStateOf<String?>(null)}
    var notice by remember {mutableStateOf<String?>(null)}
    var ask by remember {mutableStateOf<JSONObject?>(null)}
    var connection by remember {mutableStateOf<Channel<JSONObject>?>(null)}
    var closeTunnel by remember {mutableStateOf<(() -> Unit)?>(null)}
    var job by remember {mutableStateOf<kotlinx.coroutines.Job?>(null)}
    val list=rememberLazyListState()
    fun followLatest() {if(history.isNotEmpty()) list.requestScrollToItem(history.size)}


    fun stop() {
        voiceLink.unbind()
        closeTunnel?.invoke()
        closeTunnel=null
        job?.cancel()
        job=null
        connection?.close()
        connection=null
        ready=false
    }
    DisposableEffect(Unit) {onDispose {stop()}}
    BackHandler(enabled=!overlay,onBack=onBack)
    fun connect() {
        if(job!=null) return
        val queue=Channel<JSONObject>(8)
        connection=queue
        status=null
        notice=null
        job=scope.launch {
            var tunnel:LucidTunnel?=null
            try {
                // Acquire ownership within this coroutine even if the view is abandoned during SSH setup.
                withContext(Dispatchers.IO) { tunnel=open() }
                val live=tunnel ?: throw IOException()
                closeTunnel={live.close()}
                coroutineScope {
                    val hello=JSONObject().put("op","hello").put("version",1)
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
                            val row=withContext(Dispatchers.IO) {readLucidRecord(stream)} ?: break
                            when(row.optString("type")) {
                                "hello" -> {
                                    check(row.optInt("version")==1)
                                    if(herdrSession!=null) check(row.opt("paneId")==paneId && row.opt("herdrSession")==herdrSession)
                                    receivedHello=true
                                    handshakeTimer.cancel()
                                    if(row.optBoolean("reset")) history.clear()
                                    instance=row.optString("instance")
                                    after=row.optLong("after")
                                    busy=row.optBoolean("busy")
                                    permissions.clear()
                                    row.events("pending").forEach {permissions[it.optString("permissionId")]=it}
                                    if(row.optBoolean("truncated")) notice="Earlier messages expired."
                                }
                                "synced" -> {
                                    check(row.optLong("seq")==after)
                                    ready=true
                                    pendingPrompt=null
                                    voiceLink.bind(instance) {id,text ->
                                        if(!ready || busy || permissions.isNotEmpty() || pendingPrompt!=null || pendingDecision!=null)
                                            false
                                        else queue.trySend(JSONObject().put("op","prompt").put("id",id)
                                            .put("instance",instance).put("text",text)).isSuccess.also {if(it) pendingPrompt=id}
                                    }
                                }
                                "ack" -> {
                                    voiceLink.event(row)
                                    val id=row.optString("id")
                                    if(id==pendingPrompt) pendingPrompt=null
                                    if(id==pendingDecision?.first) pendingDecision=null
                                    if(!row.optBoolean("ok")) notice="Lucid didn’t accept the request. Check the conversation before trying again."
                                }
                                "error" -> {status="The host’s Lucid bridge rejected the connection."; break}
                                else -> {
                                    val seq=row.optLong("seq")
                                    if(seq!=after+1) throw IOException("Lucid event sequence changed")
                                    after=seq
                                    if(ready) voiceLink.event(row)
                                    when(row.optString("type")) {
                                        "permission" -> if(ready) permissions[row.optString("permissionId")]=row
                                        "permissionResolved" -> if(ready) permissions.remove(row.optString("permissionId"))
                                        "user" -> if(ready) busy=true
                                        "done" -> if(ready) busy=false
                                    }
                                    val follow=ready && !list.isScrollInProgress && !list.canScrollForward
                                    appendLucidHistory(history,row)
                                    if(history.size>250) history.removeAt(0)
                                    while(history.count {it.optString("type")=="image"}>8) history.removeAt(history.indexOfFirst {it.optString("type")=="image"})
                                    if(follow) followLatest()
                                }
                            }
                        }
                        if(status==null) {
                            status=if(pendingPrompt!=null || pendingDecision!=null)
                                "Disconnected before confirmation. Reconnect and check the conversation before resending."
                            else "Disconnected. Reconnect to recover the conversation."
                        }
                    } finally {
                        ready=false
                        ask=null
                        voiceLink.unbind()
                        handshakeTimer.cancel()
                        live.close()
                        writer.cancelAndJoin()
                    }
                }
            } catch(error:Exception) {
                if(error is kotlinx.coroutines.CancellationException) throw error
                status=if(pendingPrompt!=null || pendingDecision!=null)
                    "Disconnected before confirmation. Reconnect and check the conversation before resending."
                else "Couldn’t reach Lucid over SSH. Check that Lucid is running on the host."
            } finally {
                voiceLink.unbind()
                tunnel?.close()
                closeTunnel=null
                queue.close()
                ready=false
                pendingDecision=null
                pendingPrompt=null
                job=null
                connection=null
            }
        }
    }

    fun send(op:String,id:String,payload:JSONObject):Boolean =
        ready && connection?.trySend(payload.put("op",op).put("id",id).put("instance",instance))?.isSuccess==true

    fun submitMessage(text:String):Boolean {
        if(busy || text.isBlank() || pendingPrompt!=null || pendingDecision!=null || permissions.isNotEmpty()) return false
        val request=UUID.randomUUID().toString()
        if(!send("prompt",request,JSONObject().put("text",text))) return false
        pendingPrompt=request
        body=""
        return true
    }

    LaunchedEffect(Unit) {connect()}
    LaunchedEffect(ready) {if(ready) followLatest()}
    val header=agentSessionHeaderMetrics()
    Box(Modifier.fillMaxSize().then(if(overlay) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
        .safeDrawingPadding().imePadding()) {
        Column(Modifier.fillMaxSize().padding(start=12.dp,end=12.dp,bottom=12.dp),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(!ready) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(top=header.height),contentAlignment=Alignment.Center) {
                    Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        if(job!=null || status==null) {
                            CircularProgressIndicator()
                            Text("Connecting to Lucid…",Modifier.semantics {liveRegion=LiveRegionMode.Polite})
                        } else {
                            Text(status.orEmpty(),Modifier.semantics {liveRegion=LiveRegionMode.Polite})
                            OutlinedButton(onClick=::connect) {Text("Retry connection")}
                        }
                    }
                }
            } else {
            LazyColumn(state=list,modifier=Modifier.weight(1f).fillMaxWidth(),
                contentPadding=PaddingValues(top=header.fadeHeight+4.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                items(history,key={it.optLong("seq")}) { row ->
                    when(row.optString("type")) {
                        "user","text" -> Surface(shape=PocketPanelShape,color=if(row.optString("type")=="user") PocketInk.copy(alpha=.12f) else PocketBlack) {
                            Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                if(!row.optBoolean("continuesReply"))
                                    Text(if(row.optString("type")=="user") "You" else "Agent",style=MaterialTheme.typography.labelLarge)
                                SelectionContainer {Text(lucidSafeDisplay(row.optString("text"),48000))}
                            }
                        }
                        "progress" -> lucidSafeDisplay(listOf(row.optString("title"),row.optString("status"))
                            .filter(String::isNotBlank).joinToString(" · ")).takeIf(String::isNotBlank)?.let {
                                LucidStatusUpdate("Progress",listOf(it))
                            }
                        "plan" -> LucidStatusUpdate("Plan",row.events("entries").map { entry ->
                            lucidSafeDisplay(listOf(entry.optString("text"),entry.optString("status"))
                                .filter(String::isNotBlank).joinToString(" · "))
                        }.filter(String::isNotBlank))
                        "permission" -> if(row.optString("permissionId") !in permissions) {
                            val id=row.optString("permissionId")
                            val result=history.lastOrNull {it.optString("type")=="permissionResolved" && it.optString("permissionId")==id}
                            val chosen=row.events("options").firstOrNull {it.optString("id")==result?.optString("optionId")}
                            val outcome=when {
                                result?.optBoolean("cancelled")==true || chosen?.optString("kind")=="reject_once" -> "Declined"
                                chosen?.optString("kind")=="allow_once" -> "Allowed once"
                                else -> "Approval closed"
                            }
                            Text("$outcome · "+lucidSafeDisplay(row.optString("title"),500),style=MaterialTheme.typography.bodyMedium)
                        }
                        "image" -> LucidInlineImage(row)
                        "done" -> if(row.optString("reason")=="agent_error") Text("The ACP agent couldn’t complete the turn.")
                    }
                }
                item(key="conversation-end") {Spacer(Modifier.height(1.dp))}
            }
            notice?.let {Text(it,Modifier.semantics {liveRegion=LiveRegionMode.Polite})}
            // Pending decisions remain reachable even if the user scrolls or the transcript is replayed.
            val permission=permissions.values.firstOrNull()
            if(ready && permission!=null) {
                val id=permission.optString("permissionId")
                Column(verticalArrangement=Arrangement.spacedBy(4.dp)){
                    Text("Approval needed · "+lucidSafeDisplay(permission.optString("title"),500),
                        Modifier.semantics {liveRegion=LiveRegionMode.Polite})
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled=pendingDecision==null,onClick={ask=permission}){Text("Review")}
                        TextButton(enabled=pendingDecision==null,onClick={
                            val request=UUID.randomUUID().toString()
                            if(send("permission",request,JSONObject().put("permissionId",id).put("cancel",true))) pendingDecision=request to id
                        }) {Text("Decline")}
                    }
                }
            }
            val inCall=voice.phase.showsCallControls
            voice.audioNotice?.let {Text(it,Modifier.semantics {liveRegion=LiveRegionMode.Polite})}
            val showCall=body.isBlank() && (voice.canStartFromDock || inCall)
            if(inCall && !showCall && !overlay) LiveVoiceDockControl(voice,inputEnabled=true)
            val trailing:@Composable ()->Unit = {
                if(showCall && !overlay) LiveVoiceDockControl(voice,inputEnabled=true)
                else LucidSendButton(enabled=body.isNotBlank() && !busy && pendingPrompt==null &&
                    pendingDecision==null && permissions.isEmpty() && !overlay,onSend={submitMessage(body)})
            }
            if(!inCall && !overlay) TerminalDictationControls(
                enabled=true,terminalIdentity={connection.takeIf {ready && !voice.phase.showsCallControls}},
                send={id, transcript, autoSend, allowed, completed ->
                    val draft=lucidDictationDraft(body,transcript)
                    if(!allowed() || !ready || id!==connection || draft==null) false
                    else {
                        if(!autoSend || !submitMessage(draft)) body=draft
                        completed(true)
                        true
                    }
                },
                pressEnter=dictationAutoSend,onExclusiveDock={},chat=true,
            ) {mic -> LucidMessageCapsule(body,{body=it.take(12000)},busy,mic,trailing)}
            else LucidMessageCapsule(body,{body=it.take(12000)},busy,
                {if(inCall && !overlay) LiveVoiceAudioControls(voice)},trailing)
            }
        }
        AgentSessionHeader(title,"Back to agents",onBack,onDetails,modifier=Modifier.align(Alignment.TopStart))
    }
    if(ready && !overlay) ask?.let { permission ->
        val id=permission.optString("permissionId")
        AlertDialog(onDismissRequest={ask=null},title={Text("Review tool approval")},
            text={Column(Modifier.heightIn(max=280.dp).fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(lucidSafeDisplay(permission.optString("title"),500))
                val detail=lucidSafeDisplay(permission.optString("detail"),1000)
                if(detail.isNotBlank()) {
                    SelectionContainer {Text(detail,style=MaterialTheme.typography.bodySmall)}
                    HorizontalDivider()
                }
                permission.events("options").take(8).forEach { option ->
                    val permit=option.optString("kind")=="allow_once"
                    TextButton(enabled=ready && id in permissions && pendingDecision==null,onClick={
                        val request=UUID.randomUUID().toString()
                        if(send("permission",request,JSONObject().put("permissionId",id).put("optionId",option.optString("id")))) pendingDecision=request to id
                        ask=null
                    }) {Text((if(permit) "Allow once: " else "Reject: ")+lucidSafeDisplay(option.optString("name"),160))}
                }
            }},
            confirmButton={TextButton(onClick={ask=null}){Text("Close")}})
    }
}

internal fun lucidDictationDraft(current:String,transcript:String):String? {
    val speech=transcript.trim().takeIf(String::isNotBlank) ?: return null
    if(current.isBlank()) return speech.take(12000)
    val suffix=if(current.last().isWhitespace()) speech else " "+speech
    return (current+suffix).take(12000).takeIf {it.length>current.length}
}

@Composable private fun LucidMessageCapsule(value:String,onChange:(String)->Unit,busy:Boolean,
    mic:@Composable ()->Unit,trailing:@Composable ()->Unit,
) {
    var focused by remember {mutableStateOf(false)}
    val ink=MaterialTheme.typography.bodyLarge.copy(color=PocketInk)
    val label="Message or answer"
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(28.dp),color=PocketBlack,contentColor=PocketInk,
        border=BorderStroke(if(focused) 2.dp else 1.dp,PocketOutline)) {
        Row(Modifier.heightIn(min=56.dp).padding(start=16.dp,end=4.dp,top=4.dp,bottom=4.dp),
            horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
            BasicTextField(value,onChange,maxLines=4,textStyle=ink,cursorBrush=SolidColor(PocketInk),
                modifier=Modifier.weight(1f).padding(vertical=4.dp).onFocusChanged {focused=it.isFocused}
                    .semantics {contentDescription=label},
                decorationBox={ input ->
                    Box {
                        if(value.isEmpty()) Text(if(busy) "Agent working…" else label,style=ink.copy(color=PocketInk.copy(alpha=.7f)))
                        input()
                    }
                })
            mic()
            trailing()
        }
    }
}

@Composable private fun LucidSendButton(enabled:Boolean,onSend:()->Unit) {
    PocketIconControl("Send message",onSend,48.dp,enabled=enabled) { color ->
        Canvas(Modifier.size(24.dp)) {
            val stroke=PocketGlyphStroke.toPx()
            val top=Offset(size.width*.5f,size.height*.22f)
            drawLine(color,Offset(size.width*.5f,size.height*.78f),top,stroke,StrokeCap.Round)
            drawLine(color,top,Offset(size.width*.23f,size.height*.49f),stroke,StrokeCap.Round)
            drawLine(color,top,Offset(size.width*.77f,size.height*.49f),stroke,StrokeCap.Round)
        }
    }
}

@Composable
private fun LucidStatusUpdate(label:String,lines:List<String>) {
    if(lines.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=4.dp),
        verticalArrangement=Arrangement.spacedBy(2.dp)) {
        Text(label,style=MaterialTheme.typography.labelSmall,color=PocketInk.copy(alpha=.75f))
        lines.forEach {Text(it,style=MaterialTheme.typography.bodyMedium,color=PocketInk.copy(alpha=.82f))}
    }
}

@Composable
private fun LucidInlineImage(row:JSONObject) {
    val payload=row.optString("data")
    val bitmap by produceState<android.graphics.Bitmap?>(null,payload) {
        value=withContext(Dispatchers.Default) {
            if(payload.length !in 1..384000 || row.optString("mimeType") !in setOf("image/png","image/jpeg","image/webp")) return@withContext null
            runCatching {
                val bytes=Base64.getDecoder().decode(payload)
                val opts=BitmapFactory.Options().apply {inJustDecodeBounds=true}
                BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
                if(opts.outWidth !in 1..2048 || opts.outHeight !in 1..2048 ||
                    opts.outMimeType !in setOf("image/png","image/jpeg","image/webp")) return@runCatching null
                BitmapFactory.decodeByteArray(bytes,0,bytes.size)
            }.getOrNull()
        }
    }
    bitmap?.let {Image(it.asImageBitmap(),"Image from the agent",Modifier.fillMaxWidth().heightIn(max=260.dp))}
        ?: Text("Agent image",style=MaterialTheme.typography.bodyMedium)
}

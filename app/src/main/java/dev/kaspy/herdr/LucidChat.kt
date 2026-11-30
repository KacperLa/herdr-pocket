package dev.kaspy.herdr

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import android.graphics.BitmapFactory
import java.io.BufferedInputStream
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

private fun JSONObject.events(name:String):List<JSONObject> {
    val rows=optJSONArray(name) ?: return emptyList()
    return (0 until rows.length().coerceAtMost(32)).mapNotNull {rows.optJSONObject(it)}
}

private enum class LucidPendingKind { PROMPT, DECISION, STOP }
private data class LucidPendingRequest(val kind:LucidPendingKind,val permissionId:String?=null)

@Composable
internal fun LucidChatScreen(open:()->LucidTunnel,paneId:String,herdrSession:String?,title:String,overlay:Boolean,voice:PocketLiveVoice,voiceLink:LucidVoiceLink,
    avatarScope:AgentAvatarScope?,avatarAddress:String,dictationAutoSend:Boolean,onBack:()->Unit,onDetails:()->Unit,
) {
    val scope=rememberCoroutineScope()
    val history=remember { mutableStateListOf<JSONObject>() }
    val permissions=remember { mutableStateMapOf<String,JSONObject>() }
    var body by remember {mutableStateOf("")}
    var instance by remember {mutableStateOf("")}
    var after by remember {mutableLongStateOf(0)}
    var busy by remember {mutableStateOf(false)}
    var canCancelTurn by remember {mutableStateOf(false)}
    var activeTurnSeq by remember {mutableLongStateOf(0)}
    val pending=remember {mutableStateMapOf<String,LucidPendingRequest>()}
    var activity by remember {mutableStateOf<String?>(null)}
    var ready by remember {mutableStateOf(false)}
    var status by remember {mutableStateOf<String?>(null)}
    var notice by remember {mutableStateOf<String?>(null)}
    var reviewedPermissionId by remember {mutableStateOf<String?>(null)}
    var connection by remember {mutableStateOf<Channel<JSONObject>?>(null)}
    var closeTunnel by remember {mutableStateOf<(() -> Unit)?>(null)}
    var job by remember {mutableStateOf<kotlinx.coroutines.Job?>(null)}
    val list=rememberLazyListState()
    val canJumpToBottom by remember {derivedStateOf {list.canScrollForward}}
    val transcript by remember {derivedStateOf {lucidTranscriptItems(history)}}
    fun followLatest() {if(transcript.isNotEmpty()) list.requestScrollToItem(transcript.size)}
    fun hasPending(kind:LucidPendingKind)=pending.values.any {it.kind==kind}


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
                                        activity=null
                                    }
                                    instance=row.optString("instance")
                                    after=row.optLong("after")
                                    busy=row.optBoolean("busy")
                                    canCancelTurn=row.optBoolean("canCancelTurn")
                                    activeTurnSeq=row.optLong("activeTurnSeq",0)
                                    permissions.clear()
                                    if(row.optBoolean("truncated")) notice="Earlier messages expired."
                                }
                                "pendingPermission" -> {
                                    check(receivedHello && !ready)
                                    permissions[row.optString("permissionId")]=row
                                }
                                "synced" -> {
                                    check(row.optLong("seq")==after)
                                    if(!busy) activity=null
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
                                    if(ready) voiceLink.event(row)
                                    when(row.optString("type")) {
                                        "permission" -> if(ready) permissions[row.optString("permissionId")]=row
                                        "permissionResolved" -> if(ready) {
                                            val permissionId=row.optString("permissionId")
                                            permissions.remove(permissionId)
                                            if(reviewedPermissionId==permissionId) reviewedPermissionId=null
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
                                    val follow=ready && !list.isScrollInProgress && !list.canScrollForward
                                    activity=lucidActivityUpdate(activity,row)
                                    val historyRow=if(row.optString("type")=="permission")
                                        JSONObject().put("type","permission").put("seq",seq)
                                            .put("permissionId",row.optString("permissionId"))
                                    else row
                                    appendLucidHistory(history,historyRow)
                                    if(history.size>250) history.removeAt(0)
                                    while(history.count {it.optString("type")=="image"}>8) history.removeAt(history.indexOfFirst {it.optString("type")=="image"})
                                    if(follow) followLatest()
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
                        reviewedPermissionId=null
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
                connection=null
            }
        }
    }

    fun send(op:String,id:String,payload:JSONObject):Boolean =
        ready && connection?.trySend(payload.put("op",op).put("id",id).put("instance",instance))?.isSuccess==true

    fun submitMessage(text:String):Boolean {
        if(busy || text.isBlank() || pending.isNotEmpty() || permissions.isNotEmpty()) return false
        val request=UUID.randomUUID().toString()
        if(!send("prompt",request,JSONObject().put("text",text))) return false
        pending[request]=LucidPendingRequest(LucidPendingKind.PROMPT)
        body=""
        return true
    }

    fun requestStop() {
        if(!canCancelTurn || !busy || activeTurnSeq<=0 || hasPending(LucidPendingKind.STOP)) return
        val id=UUID.randomUUID().toString()
        if(send("cancelTurn",id,JSONObject().put("turnSeq",activeTurnSeq))) {
            notice=null
            pending[id]=LucidPendingRequest(LucidPendingKind.STOP)
        } else notice="Couldn’t send the stop request. Try again."
    }

    val stopRequest=pending.entries.firstOrNull {it.value.kind==LucidPendingKind.STOP}?.key
    LaunchedEffect(stopRequest) {
        if(stopRequest!=null) {
            delay(10_000)
            if(pending[stopRequest]!=null) {
                pending.remove(stopRequest)
                notice="Lucid hasn’t confirmed the turn stopped."
            }
        }
    }
    LaunchedEffect(Unit) {connect()}
    LaunchedEffect(ready) {if(ready) followLatest()}
    val header=agentSessionHeaderMetrics()
    Box(Modifier.fillMaxSize().then(if(overlay) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
        .safeDrawingPadding().imePadding()) {
        if(!ready) {
            Box(Modifier.fillMaxSize().padding(start=12.dp,end=12.dp,top=header.height,bottom=12.dp),contentAlignment=Alignment.Center) {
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
        } else LucidChatViewport(
            jumpToBottom=if(canJumpToBottom && !overlay) ::followLatest else null,
            transcript={bottomPadding ->
                LazyColumn(state=list,modifier=Modifier.fillMaxSize(),
                    contentPadding=PaddingValues(start=12.dp,end=12.dp,top=header.fadeHeight+4.dp,bottom=bottomPadding),
                    verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    items(transcript,key={ entry ->
                        when(entry) {
                            is LucidTranscriptItem.Event -> entry.row.optLong("seq")
                            is LucidTranscriptItem.Progress -> "progress:$instance:${entry.firstSeq}"
                        }
                    }) { entry ->
                        if(entry is LucidTranscriptItem.Progress) {
                            LucidProgressGroup(entry.lines)
                            return@items
                        }
                        val row=(entry as LucidTranscriptItem.Event).row
                        when(row.optString("type")) {
                            "user","text" -> LucidTextBubble(
                                outgoing=row.optString("type")=="user",
                                continuation=row.optBoolean("continuesReply"),
                                text=row.optString("text"),
                            )
                            "plan" -> LucidStatusUpdate("Plan",row.events("entries").map { entry ->
                                lucidSafeDisplay(listOf(entry.optString("text"),entry.optString("status"))
                                    .filter(String::isNotBlank).joinToString(" · "))
                            }.filter(String::isNotBlank))
                            "permission" -> if(row.optString("permissionId") !in permissions) {
                                val id=row.optString("permissionId")
                                val result=history.lastOrNull {it.optString("type")=="permissionResolved" && it.optString("permissionId")==id}
                                val outcome=when {
                                    result?.optBoolean("cancelled")==true -> "Approval canceled"
                                    result!=null -> "Approval answered"
                                    else -> "Approval closed"
                                }
                                Text(outcome,style=MaterialTheme.typography.bodyMedium)
                            }
                            "image" -> LucidInlineImage(row)
                            "done" -> when(row.optString("reason")) {
                                "agent_error" -> Text("The ACP agent couldn’t complete the turn.")
                                "cancelled" -> Text("Turn stopped.",style=MaterialTheme.typography.bodyMedium,
                                    modifier=Modifier.semantics {liveRegion=LiveRegionMode.Polite})
                                else -> Unit
                            }
                        }
                    }
                    item(key="conversation-end") {
                        if(busy && permissions.isEmpty()) LucidActivityRow(avatarScope,avatarAddress,activity)
                        else Spacer(Modifier.height(1.dp))
                    }
                }
            },
            composer={
                notice?.let {Text(it,Modifier.semantics {liveRegion=LiveRegionMode.Polite})}
                // Keep the oldest pending approval reachable above the compose box.
                val permission=permissions.values.minByOrNull {it.optString("permissionId").substringAfter("perm_").toLongOrNull() ?: Long.MAX_VALUE}
                if(permission!=null && !overlay) {
                    val id=permission.optString("permissionId")
                    LucidApprovalCard(
                        permission=permission,
                        count=permissions.size,
                        expanded=reviewedPermissionId==id,
                        submitting=hasPending(LucidPendingKind.DECISION),
                        onToggle={reviewedPermissionId=if(reviewedPermissionId==id) null else id},
                        onDecision={optionId ->
                            if(ready && id in permissions && !hasPending(LucidPendingKind.DECISION)) {
                                val request=UUID.randomUUID().toString()
                                val payload=JSONObject().put("permissionId",id)
                                if(optionId==null) payload.put("cancel",true) else payload.put("optionId",optionId)
                                if(send("permission",request,payload)) {
                                    notice=null
                                    pending[request]=LucidPendingRequest(LucidPendingKind.DECISION,permissionId=id)
                                } else notice="Couldn’t send your approval decision. Try again."
                            }
                        },
                    )
                }
                val inCall=voice.phase.showsCallControls
                voice.audioNotice?.let {Text(it,Modifier.semantics {liveRegion=LiveRegionMode.Polite})}
                val showStop=canCancelTurn && busy && activeTurnSeq>0 && !overlay
                val showCall=!showStop && body.isBlank() && (voice.canStartFromDock || inCall)
                if(hasPending(LucidPendingKind.STOP)) Text("Stopping…",Modifier.semantics {liveRegion=LiveRegionMode.Polite})
                if(inCall && !showCall && !overlay) LiveVoiceDockControl(voice,inputEnabled=true)
                val trailing:@Composable ()->Unit = {
                    if(showStop) LucidStopButton(enabled=!hasPending(LucidPendingKind.STOP),onStop=::requestStop)
                    else if(showCall && !overlay) LiveVoiceDockControl(voice,inputEnabled=true)
                    else LucidSendButton(enabled=body.isNotBlank() && !busy && pending.isEmpty() &&
                        permissions.isEmpty() && !overlay,onSend={submitMessage(body)})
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
                ) {mic -> LucidMessageCapsule(body,{body=it.take(12000)},mic,trailing)}
                else LucidMessageCapsule(body,{body=it.take(12000)},
                    {if(inCall && !overlay) LiveVoiceAudioControls(voice)},trailing)
            },
        )
        AgentSessionHeader(title,"Back to agents",onBack,onDetails,modifier=Modifier.align(Alignment.TopStart))
    }
}

@Composable
private fun LucidApprovalCard(
    permission:JSONObject,
    count:Int,
    expanded:Boolean,
    submitting:Boolean,
    onToggle:()->Unit,
    onDecision:(String?)->Unit,
) {
    val card=readLucidApprovalCard(permission)
    val headingText=if(count>1) "Approval needed · $count pending" else "Approval needed"
    Surface(shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.surface,
        border=BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=8.dp)) {
            Text(headingText,style=MaterialTheme.typography.labelLarge,
                modifier=Modifier.semantics {heading();liveRegion=LiveRegionMode.Polite})
            if(!expanded) Text(card.title,style=MaterialTheme.typography.bodyMedium,
                maxLines=2,overflow=TextOverflow.Ellipsis)
            Row(verticalAlignment=Alignment.CenterVertically) {
                TextButton(onClick=onToggle) {Text(if(expanded) "Hide details" else "Review")}
                if(submitting) Text("Sending…",Modifier.semantics {liveRegion=LiveRegionMode.Polite})
            }
            if(expanded) {
                Column(Modifier.heightIn(max=180.dp).fillMaxWidth().verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Column {
                            Text(card.title,style=MaterialTheme.typography.bodyMedium)
                            if(card.description.isNotEmpty()) Text(card.description,style=MaterialTheme.typography.bodySmall)
                            if(card.detail.isNotEmpty()) Text(card.detail,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    HorizontalDivider()
                    card.options.forEachIndexed {index,option ->
                        TextButton(enabled=!submitting,onClick={onDecision(option.id)}) {
                            Text("${index+1}. ${option.name}"+if(option.kind.isEmpty()) "" else " (${option.kind})")
                        }
                    }
                    TextButton(enabled=!submitting,onClick={onDecision(null)}) {Text(card.cancelLabel)}
                }
            }
        }
    }
}

/**
 * Measure the bottom controls first (including IME-driven sizing, notices and approvals).
 * Padding is inside the scrollable list so old messages can pass underneath the fade,
 * but the newest message can stop entirely above it.
 */
@Composable
private fun LucidChatViewport(
    jumpToBottom:(()->Unit)?,
    transcript:@Composable (Dp)->Unit,
    composer:@Composable ()->Unit,
) {
    SubcomposeLayout(Modifier.fillMaxSize()) { constraints ->
        val dock=subcompose("composer") {
            Box(Modifier.fillMaxWidth()) {
                Box(Modifier.matchParentSize().background(agentSessionEdgeFade(atBottom=true)))
                Column(Modifier.fillMaxWidth().padding(
                    start=12.dp,end=12.dp,top=AgentSessionFadeExtension,bottom=12.dp,
                ),verticalArrangement=Arrangement.spacedBy(8.dp)) {composer()}
            }
        }.single().measure(constraints.copy(minHeight=0))
        val messages=subcompose("transcript") {
            transcript(dock.height.toDp()+8.dp)
        }.single().measure(Constraints.fixed(constraints.maxWidth,constraints.maxHeight))
        val dockTop=constraints.maxHeight-dock.height
        val buttonBottom=dockTop+8.dp.roundToPx()
        val button=if(jumpToBottom!=null && buttonBottom>=PocketControlSize.roundToPx()) {
            subcompose("jump-to-bottom") {LucidJumpToBottom(jumpToBottom)}.single()
                .measure(constraints.copy(minWidth=0,minHeight=0))
        } else null
        layout(constraints.maxWidth,constraints.maxHeight) {
            messages.placeRelative(0,0)
            dock.placeRelative(0,dockTop,zIndex=1f)
            button?.placeRelative((constraints.maxWidth-button.width)/2,buttonBottom-button.height,zIndex=2f)
        }
    }
}

@Composable
private fun LucidJumpToBottom(onClick:()->Unit) {
    Surface(
        onClick=onClick,shape=CircleShape,color=PocketSelected,contentColor=PocketInk,
        border=BorderStroke(1.dp,PocketInk.copy(alpha=.24f)),
        modifier=Modifier.size(PocketControlSize).semantics {
            contentDescription="Jump to bottom"
            role=Role.Button
        },
    ) {
        Box(contentAlignment=Alignment.Center) {
            Canvas(Modifier.size(24.dp)) {
                val center=Offset(size.width*.5f,size.height*.64f)
                val y=size.height*.36f
                val stroke=PocketGlyphStroke.toPx()
                drawLine(PocketInk,Offset(size.width*.2f,y),center,stroke,StrokeCap.Round)
                drawLine(PocketInk,center,Offset(size.width*.8f,y),stroke,StrokeCap.Round)
            }
        }
    }
}

internal fun lucidDictationDraft(current:String,transcript:String):String? {
    val speech=transcript.trim().takeIf(String::isNotBlank) ?: return null
    if(current.isBlank()) return speech.take(12000)
    val suffix=if(current.last().isWhitespace()) speech else " "+speech
    return (current+suffix).take(12000).takeIf {it.length>current.length}
}

@Composable private fun LucidMessageCapsule(value:String,onChange:(String)->Unit,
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
                        if(value.isEmpty()) Text(label,style=ink.copy(color=PocketInk.copy(alpha=.7f)))
                        input()
                    }
                })
            mic()
            trailing()
        }
    }
}

@Composable private fun LucidStopButton(enabled:Boolean,onStop:()->Unit) {
    PocketIconControl("Stop agent",onStop,48.dp,enabled=enabled) { color ->
        Box(Modifier.size(14.dp).background(color,RoundedCornerShape(2.dp)))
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
private fun LucidActivityRow(scope:AgentAvatarScope?,address:String,activity:String?) {
    Row(Modifier.fillMaxWidth().padding(horizontal=4.dp).semantics {liveRegion=LiveRegionMode.Polite},
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        AgentFaceAvatar(scope,address,status=null,statusDescription=null,diameter=28.dp)
        Text(activity ?: "Agent working…",Modifier.weight(1f),color=PocketInk.copy(alpha=.75f),
            style=MaterialTheme.typography.bodyMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}

@Composable
private fun LucidTextBubble(outgoing:Boolean,continuation:Boolean,text:String) {
    val message=remember(text) { renderLucidMarkdown(text) }
    Box(Modifier.fillMaxWidth(),contentAlignment=if(outgoing) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            modifier=Modifier.fillMaxWidth(.86f).wrapContentWidth(
                align=if(outgoing) Alignment.End else Alignment.Start,
            ),
            shape=PocketPanelShape,
            color=PocketInk.copy(alpha=if(outgoing) .12f else .07f),
            contentColor=PocketInk,
        ) {
            SelectionContainer(Modifier.padding(10.dp)) {
                Text(message,Modifier.semantics {
                    if(!continuation) stateDescription=if(outgoing) "You" else "Agent"
                })
            }
        }
    }
}

@Composable
private fun LucidProgressGroup(lines:List<String>) {
    var expanded by rememberSaveable {mutableStateOf(false)}
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min=48.dp)
                .clickable(role=Role.Button,onClickLabel=if(expanded) "Collapse progress" else "Expand progress") {
                    expanded=!expanded
                }
                .semantics {
                    heading()
                    stateDescription=if(expanded) "Expanded" else "Collapsed"
                }.padding(horizontal=10.dp),
            verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp),
        ) {
            Text("Progress · ${lines.size}",Modifier.weight(1f),
                style=MaterialTheme.typography.labelMedium,color=PocketInk.copy(alpha=.82f))
            Canvas(Modifier.size(16.dp)) {
                val middle=Offset(size.width*.5f,size.height*(if(expanded) .35f else .65f))
                val edgeY=size.height*(if(expanded) .65f else .35f)
                val stroke=PocketGlyphStroke.toPx()
                drawLine(PocketInk,Offset(size.width*.22f,edgeY),middle,stroke,StrokeCap.Round)
                drawLine(PocketInk,middle,Offset(size.width*.78f,edgeY),stroke,StrokeCap.Round)
            }
        }
        if(expanded) Column(Modifier.fillMaxWidth().padding(start=20.dp,end=10.dp,bottom=8.dp),
            verticalArrangement=Arrangement.spacedBy(6.dp)) {
            lines.forEach {Text(it,style=MaterialTheme.typography.bodyMedium,color=PocketInk.copy(alpha=.82f))}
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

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
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private fun JSONObject.events(name:String):List<JSONObject> {
    val rows=optJSONArray(name) ?: return emptyList()
    return (0 until rows.length().coerceAtMost(32)).mapNotNull {rows.optJSONObject(it)}
}

@Composable
internal fun LucidChatScreen(open:()->LucidTunnel,paneId:String,herdrSession:String?,title:String,overlay:Boolean,voice:PocketLiveVoice,voiceLink:LucidVoiceLink,
    avatarScope:AgentAvatarScope?,avatarAddress:String,dictationAutoSend:Boolean,onBack:()->Unit,onDetails:()->Unit,
) {
    val scope=rememberCoroutineScope()
    var body by remember {mutableStateOf("")}
    var reviewedPermissionId by remember {mutableStateOf<String?>(null)}
    val list=rememberLazyListState()
    val canJumpToBottom by remember {derivedStateOf {list.canScrollForward}}
    val history=remember {mutableStateListOf<JSONObject>()}
    val transcript by remember {derivedStateOf {lucidTranscriptItems(history)}}
    val activity by remember {derivedStateOf {lucidActivity(history)}}
    fun followLatest(historyTruncated:Boolean) {
        val endIndex=transcript.size + if(historyTruncated) 1 else 0
        if(endIndex>0) list.requestScrollToItem(endIndex)
    }
    val session=remember {LucidChatSession(history,open,paneId,herdrSession,voiceLink,scope,
        atBottom={!list.isScrollInProgress && !list.canScrollForward},follow=::followLatest)}

    DisposableEffect(Unit) {onDispose {session.close()}}
    BackHandler(enabled=!overlay,onBack=onBack)
    LaunchedEffect(Unit) {session.connect()}
    LaunchedEffect(session.ready) {if(session.ready) followLatest(session.historyTruncated)}
    val reviewed=reviewedPermissionId?.takeIf {lucidPermission(session.permissions,it)!=null}
    val header=agentSessionHeaderMetrics()
    val inCall=voice.phase.showsCallControls
    Box(Modifier.fillMaxSize().then(if(overlay) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
        .safeDrawingPadding().imePadding()) {
        LucidChatViewport(
            header=header,
            showCallBar=inCall && !overlay,
            callBar={LiveVoiceCallBar(voice,avatarScope,avatarAddress)},
            jumpToBottom=if(session.ready && canJumpToBottom && !overlay) ({followLatest(session.historyTruncated)}) else null,
            transcript={topPadding,bottomPadding ->
                if(!session.ready) {
                    Box(Modifier.fillMaxSize().padding(start=12.dp,end=12.dp,top=topPadding,bottom=12.dp),
                        contentAlignment=Alignment.Center) {
                        Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            if(session.running || session.status==null) {
                                CircularProgressIndicator()
                                Text("Connecting to Lucid…",Modifier.semantics {liveRegion=LiveRegionMode.Polite})
                            } else {
                                Text(session.status.orEmpty(),Modifier.semantics {liveRegion=LiveRegionMode.Polite})
                                OutlinedButton(onClick={session.connect()}) {Text("Retry connection")}
                            }
                        }
                    }
                } else
                LazyColumn(state=list,modifier=Modifier.fillMaxSize(),
                    contentPadding=PaddingValues(start=12.dp,end=12.dp,top=topPadding,bottom=bottomPadding),
                    verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    if(session.historyTruncated) {
                        item(key="conversation-history-limit") {
                            Text(
                                "Older messages aren’t available here. Check the Lucid terminal (TUI) for earlier history.",
                                modifier=Modifier.fillMaxWidth().padding(vertical=4.dp),
                                color=MaterialTheme.colorScheme.onSurfaceVariant,
                                style=MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    items(transcript,key={ entry ->
                        when(entry) {
                            is LucidTranscriptItem.Event -> entry.row.optLong("seq")
                            is LucidTranscriptItem.Progress -> "progress:${session.instance}:${entry.firstSeq}"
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
                            "permission" -> if(lucidPermission(session.permissions,row.optString("permissionId"))==null) {
                                val id=row.optString("permissionId")
                                val result=session.history.lastOrNull {it.optString("type")=="permissionResolved" && it.optString("permissionId")==id}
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
                        if(session.busy && session.permissions.isEmpty()) LucidActivityRow(avatarScope,avatarAddress,activity)
                        else Spacer(Modifier.height(1.dp))
                    }
                }
            },
            showComposer=session.ready,
            composer={
                session.notice?.let {Text(it,Modifier.semantics {liveRegion=LiveRegionMode.Polite})}
                // Arrival order keeps the oldest pending approval first above the compose box.
                val permission=session.permissions.firstOrNull()
                if(permission!=null && !overlay) {
                    val id=permission.optString("permissionId")
                    LucidApprovalCard(
                        permission=permission,
                        count=session.permissions.size,
                        expanded=reviewed==id,
                        submitting=session.awaitingDecision,
                        onToggle={reviewedPermissionId=if(reviewedPermissionId==id) null else id},
                        onDecision={optionId -> session.decide(id,optionId)},
                    )
                }
                val action=lucidComposeAction(
                    canStop=session.busy && session.activeTurnSeq>0 && !overlay,
                    hasDraft=body.isNotBlank(),
                    canStartCall=voice.canStartFromDock && !overlay,
                    inCall=inCall,
                )
                val trailing:@Composable ()->Unit = {
                    when(action) {
                        LucidComposeAction.Stop -> LucidStopButton(stopping=session.awaitingStop,onStop={session.requestStop()})
                        LucidComposeAction.Call -> LiveVoiceStartControl(voice)
                        LucidComposeAction.Send -> LucidSendButton(enabled=body.isNotBlank() && !session.busy && !session.awaitingAck &&
                            session.permissions.isEmpty() && !overlay,onSend={if(session.submitPrompt(body)) body=""})
                    }
                }
                val allowDictation=!inCall && !overlay
                TerminalDictationControls(
                    enabled=allowDictation,buttonEnabled=allowDictation,
                    terminalIdentity={session.connectionIdentity.takeIf {session.ready && !voice.phase.showsCallControls}},
                    send={id, transcript, autoSend, allowed, completed ->
                        val draft=lucidDictationDraft(body,transcript)
                        if(!allowed() || !session.ready || id!==session.connectionIdentity || draft==null) false
                        else {
                            if(!autoSend || !session.submitPrompt(draft)) body=draft
                            completed(true)
                            true
                        }
                    },
                    pressEnter=dictationAutoSend,onExclusiveDock={},chat=true,
                ) {mic -> LucidMessageCapsule(body,{body=it.take(12000)},{if(allowDictation) mic()},trailing)}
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
    val decision=card as? LucidApprovalCardModel.Actionable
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
            if(decision==null) Text(LucidApprovalNeedsTerminal,
                style=MaterialTheme.typography.bodySmall,
                modifier=Modifier.semantics {liveRegion=LiveRegionMode.Polite})
            if(expanded) {
                Column(Modifier.heightIn(max=180.dp).fillMaxWidth().verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Column {
                            Text(card.title,style=MaterialTheme.typography.bodyMedium)
                            if(card.description.isNotEmpty()) Text(card.description,style=MaterialTheme.typography.bodySmall)
                            if(card.detail.isNotEmpty()) Text(card.detail,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    if(decision!=null) {
                        HorizontalDivider()
                        decision.options.forEachIndexed {index,option ->
                            TextButton(enabled=!submitting,onClick={onDecision(option.id)}) {
                                Text("${index+1}. ${option.name}"+if(option.kind.isEmpty()) "" else " (${option.kind})")
                            }
                        }
                        TextButton(enabled=!submitting,onClick={onDecision(null)}) {Text(decision.cancelLabel)}
                    }
                }
            }
        }
    }
}

/** Adjusting a malformed or unsupported approval happens in the pty, not the chat. */
private const val LucidApprovalNeedsTerminal =
    "Lucid sent an approval Pocket can’t display. Answer it in the terminal: Agents → Open terminal."

/**
 * The call bar and composer stay pinned outside the scrollable chat.
 * Measure both before the transcript so neither covers its first or last message.
 */
@Composable
private fun LucidChatViewport(
    header:AgentSessionHeaderMetrics,
    showCallBar:Boolean,
    callBar:@Composable ()->Unit,
    jumpToBottom:(()->Unit)?,
    transcript:@Composable (Dp,Dp)->Unit,
    showComposer:Boolean,
    composer:@Composable ()->Unit,
) {
    SubcomposeLayout(Modifier.fillMaxSize()) { constraints ->
        val barTop=(header.height+4.dp).roundToPx()
        val bar=if(showCallBar) subcompose("call-bar") {
            Box(Modifier.fillMaxWidth().padding(horizontal=12.dp)) {callBar()}
        }.single().measure(constraints.copy(minHeight=0,maxHeight=(constraints.maxHeight-barTop).coerceAtLeast(0)))
            else null
        val dock=if(showComposer) subcompose("composer") {
            Box(Modifier.fillMaxWidth()) {
                Box(Modifier.matchParentSize().background(agentSessionEdgeFade(atBottom=true)))
                Column(Modifier.fillMaxWidth().padding(
                    start=12.dp,end=12.dp,top=AgentSessionFadeExtension,bottom=12.dp,
                ),verticalArrangement=Arrangement.spacedBy(8.dp)) {composer()}
            }
        }.single().measure(constraints.copy(minHeight=0)) else null
        val topPadding=maxOf(header.fadeHeight.roundToPx(),barTop+(bar?.height ?: 0))+4.dp.roundToPx()
        val messages=subcompose("transcript") {
            transcript(topPadding.toDp(),(dock?.height ?: 0).toDp()+8.dp)
        }.single().measure(Constraints.fixed(constraints.maxWidth,constraints.maxHeight))
        val dockTop=constraints.maxHeight-(dock?.height ?: 0)
        val buttonBottom=dockTop+8.dp.roundToPx()
        val button=if(jumpToBottom!=null && buttonBottom-PocketControlSize.roundToPx()>=topPadding) {
            subcompose("jump-to-bottom") {LucidJumpToBottom(jumpToBottom)}.single()
                .measure(constraints.copy(minWidth=0,minHeight=0))
        } else null
        layout(constraints.maxWidth,constraints.maxHeight) {
            messages.placeRelative(0,0)
            dock?.placeRelative(0,dockTop,zIndex=1f)
            button?.placeRelative((constraints.maxWidth-button.width)/2,buttonBottom-button.height,zIndex=2f)
            bar?.placeRelative(0,barTop,zIndex=3f)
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

internal enum class LucidComposeAction { Stop, Call, Send }

internal fun lucidComposeAction(canStop:Boolean,hasDraft:Boolean,canStartCall:Boolean,inCall:Boolean)=when {
    canStop -> LucidComposeAction.Stop
    !hasDraft && canStartCall && !inCall -> LucidComposeAction.Call
    else -> LucidComposeAction.Send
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

@Composable private fun LucidStopButton(stopping:Boolean,onStop:()->Unit) {
    PocketIconControl("Stop agent",onStop,48.dp,enabled=!stopping,modifier=Modifier.semantics {
        if(stopping) {stateDescription="Stopping";liveRegion=LiveRegionMode.Polite}
    }) { color ->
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

package dev.kaspy.herdr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.material3.Switch
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.lifecycle.Lifecycle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LiveVoiceServiceSettings(voice:PocketLiveVoice) {
    var profile by remember(voice) {mutableStateOf(voice.profile)}
    var endpoint by remember(voice) {mutableStateOf(voice.endpoint.orEmpty())}
    // Never put the saved key, or its mask, into editable or saveable text state.
    val key=remember(voice) {TextFieldState()}
    var urlEdited by remember(voice) {mutableStateOf(false)}
    var urlFocused by remember(voice) {mutableStateOf(false)}
    var keyFocused by remember(voice) {mutableStateOf(false)}
    val focus=LocalFocusManager.current
    val normalizedEndpoint=LiveVoiceProtocol.normalizeEndpoint(endpoint.trim())
    val savedKey=voice.hasSavedApiKey(profile,normalizedEndpoint)
    val showSavedMask=savedKey && key.text.isEmpty()
    val sameScope=profile==voice.profile && normalizedEndpoint==voice.endpoint
    val enteredKey=key.text.toString().trim()
    val status=liveVoiceConnectionStatus(profile,normalizedEndpoint,enteredKey,savedKey,sameScope)
    val urlError=if(status==LiveVoiceConnectionStatus.INVALID_URL &&
        (urlEdited || voice.endpoint!=null || endpoint.isNotEmpty()))
        if(endpoint.isBlank()) "Enter a Live URL." else "Enter a valid HTTPS or WSS URL." else null
    val keyError=when {
        enteredKey.isNotEmpty() && !LiveVoiceProtocol.validBearer(enteredKey) ->
            "Use an API key without spaces or line breaks."
        status==LiveVoiceConnectionStatus.MISSING_KEY -> "Enter an API key for this service and URL."
        else -> null
    }
    val saveConnection:()->Unit = {
        if(voice.saveConnection(profile,endpoint,key.text.toString().trim())) key.clearText()
    }
    // The settings screen can disappear without a focus-loss event (Android Back).
    val saveOnExit by rememberUpdatedState(saveConnection)
    DisposableEffect(voice) {onDispose {saveOnExit()}}

    Text("Choose a trusted Live service. For an OpenAI-backed service, keep the OpenAI project key on your proxy and use its client key here.")
    for (option in LiveVoiceProfile.entries) {
        TextButton(onClick={
            profile=option
            key.clearText()
            saveConnection()
        },enabled=profile!=option) {Text(when(option) {
            LiveVoiceProfile.GPT_LIVE -> "GPT Live compatible"
            LiveVoiceProfile.FOSS_LIVE -> "FOSS-Live"
            LiveVoiceProfile.RELAY_TICKET -> "One-time relay ticket"
        })}
    }
    OutlinedTextField(value=endpoint,onValueChange={
        val next=it.take(2048)
        if(LiveVoiceProtocol.normalizeEndpoint(next.trim())!=LiveVoiceProtocol.normalizeEndpoint(endpoint.trim()))
            key.clearText()
        endpoint=next
        urlEdited=true
    },singleLine=true,label={Text("Live secure URL")},
        modifier=Modifier.fillMaxWidth().onFocusChanged {
            val wasFocused=urlFocused
            urlFocused=it.isFocused
            if(wasFocused && !urlFocused) saveConnection()
        },
        isError=urlError!=null,supportingText=urlError?.let { error -> {Text(error)} },
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=ImeAction.Done),
        keyboardActions=KeyboardActions(onDone={focus.clearFocus();saveConnection()}))
    if(profile!=LiveVoiceProfile.RELAY_TICKET) OutlinedSecureTextField(
        state=key,
        label={Text("Live API key")},
        labelPosition=TextFieldLabelPosition.Attached(alwaysMinimize=savedKey),
        placeholder=if(showSavedMask) {{Text("••••••••",Modifier.clearAndSetSemantics {})}} else null,
        modifier=Modifier.fillMaxWidth().onFocusChanged {
            val wasFocused=keyFocused
            keyFocused=it.isFocused
            if(wasFocused && !keyFocused) saveConnection()
        }.semantics {
            if(showSavedMask) stateDescription="API key saved"
        },
        isError=keyError!=null,
        supportingText=keyError?.let {error -> {Text(error)}},
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,imeAction=ImeAction.Done),
        onKeyboardAction={focus.clearFocus();saveConnection()},
        inputTransformation=InputTransformation.maxLength(2048),
        textObfuscationMode=TextObfuscationMode.Hidden,
    )
    Text(when {
        status==LiveVoiceConnectionStatus.UNCHANGED -> "Live connection saved."
        (urlError!=null || keyError!=null) && voice.endpoint!=null -> "Your last saved connection is unchanged."
        urlError!=null || keyError!=null -> "Changes aren’t saved yet."
        else -> "Connection changes save when you finish editing."
    })
    Text("The call button starts Live Voice immediately. Calls send microphone audio and verified Lucid replies to your configured service and can continue while the screen is locked. Tool approvals stay in Lucid chat.")
    var taskClearRevision by remember(voice) {mutableStateOf(0)}
    LiveTaskServiceSettings(voice,taskClearRevision)
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Switch(checked=voice.detailedDiagnostics,onCheckedChange=voice::setTestTraceCapture,
            enabled=voice.phase==LiveVoiceUiPhase.IDLE,modifier=Modifier.semantics {
                stateDescription=if(voice.detailedDiagnostics) "Capturing detailed test trace" else "Detailed test trace off"
            })
        Text("Detailed test diagnostics")
    }
    Text("Off by default. Turn on before a test call. This includes transcripts and task drafts. Turning it off clears the trace.")
    if(voice.detailedDiagnostics) TextButton(onClick=voice::clearDetailedDiagnostics) {Text("Clear test trace")}
    var diagnosticReport by remember {mutableStateOf<String?>(null)}
    TextButton(onClick={diagnosticReport=voice.diagnosticText()}) {Text("View diagnostics")}
    diagnosticReport?.let { report ->
        val context=LocalContext.current
        PocketDialog(onDismissRequest={diagnosticReport=null},title={Text("Live Voice diagnostics")},
            text={
                Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("Review before sharing. A detailed trace can contain private conversation text. Credentials and audio data are omitted.")
                    Text(if(report.length>24_000) "Preview: last 24,000 characters. Copy diagnostics includes the full retained report.\n\n"+report.takeLast(24_000)
                        else report.ifEmpty {"No diagnostic events yet. Try a call first."},
                        modifier=Modifier.heightIn(max=280.dp).verticalScroll(rememberScrollState()),fontFamily=FontFamily.Monospace)
                }
            },
            confirmButton={TextButton(enabled=report.isNotEmpty(),onClick={copyLiveDiagnostics(context,report)}) {
                Text("Copy diagnostics")
            }},
            dismissButton={TextButton(onClick={diagnosticReport=null}) {Text("Close")}})
    }
    if(voice.endpoint!=null || voice.taskEndpoint!=null) TextButton(onClick={
        if(voice.clearConfiguration()) {
            endpoint=""
            profile=LiveVoiceProfile.RELAY_TICKET
            key.clearText()
            urlEdited=false
            taskClearRevision++
        }
    }) {Text("Remove Live Voice settings and keys")}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LiveTaskServiceSettings(voice:PocketLiveVoice,clearRevision:Int) {
    val focus=LocalFocusManager.current
    var url by remember(voice,clearRevision) {mutableStateOf(voice.taskEndpoint.orEmpty())}
    var model by remember(voice,clearRevision) {mutableStateOf(voice.taskModel)}
    val key=remember(voice,clearRevision) {TextFieldState()}
    var edited by remember(voice,clearRevision) {mutableStateOf(false)}
    val endpoint=LiveTaskComposer.endpoint(url.trim())
    val saved=voice.hasTaskKey(endpoint)
    val mask=saved && key.text.isEmpty()
    val entered=key.text.toString().trim()
    val trimmedModel=model.trim()
    val status=liveTaskSettingsStatus(endpoint,trimmedModel,entered,saved,trimmedModel==voice.taskModel)
    val showErrors=edited || voice.taskEndpoint!=null
    val urlError=if(showErrors && endpoint==null) "Enter an HTTPS Chat Completions URL." else null
    val modelError=if(showErrors && !LiveTaskComposer.validModel(trimmedModel)) "Enter the exact model ID from your provider." else null
    val keyError=when {
        entered.isNotEmpty() && !LiveVoiceProtocol.validBearer(entered) -> "Use an API key without spaces or line breaks."
        endpoint!=null && !saved && entered.isEmpty() -> "Enter an API key for this URL."
        else -> null
    }
    val save:()->Unit={
        if(voice.saveTaskSettings(url,model.trim(),key.text.toString().trim())) key.clearText()
    }
    val saveOnExit by rememberUpdatedState(save)
    DisposableEffect(voice) {onDispose {saveOnExit()}}
    var urlFocused by remember {mutableStateOf(false)}
    var modelFocused by remember {mutableStateOf(false)}
    var keyFocused by remember {mutableStateOf(false)}
    Text("Task drafting")
    Text("Pocket sends the recent call transcript to this separate Chat Completions service when Live Voice delegates a task. Use a provider you trust. This service does not receive microphone audio or tool approvals.")
    OutlinedTextField(value=url,onValueChange={
        val next=it.take(2048)
        if(LiveTaskComposer.endpoint(next.trim())!=endpoint) key.clearText()
        url=next
        edited=true
    },singleLine=true,label={Text("Task API URL")},
        modifier=Modifier.fillMaxWidth().onFocusChanged {
            val previous=urlFocused
            urlFocused=it.isFocused
            if(previous && !urlFocused) save()
        },
        isError=urlError!=null,supportingText=urlError?.let {error -> {Text(error)}},
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=ImeAction.Done),
        keyboardActions=KeyboardActions(onDone={focus.clearFocus();save()}))
    OutlinedTextField(value=model,onValueChange={model=it.take(200);edited=true},
        singleLine=true,label={Text("Task model ID")},modifier=Modifier.fillMaxWidth().onFocusChanged {
            val previous=modelFocused
            modelFocused=it.isFocused
            if(previous && !modelFocused) save()
        },
        isError=modelError!=null,supportingText=modelError?.let {error -> {Text(error)}},
        keyboardOptions=KeyboardOptions(autoCorrectEnabled=false,imeAction=ImeAction.Done),
        keyboardActions=KeyboardActions(onDone={focus.clearFocus();save()}))
    OutlinedSecureTextField(state=key,label={Text("Task API key")},
        labelPosition=TextFieldLabelPosition.Attached(alwaysMinimize=saved),
        placeholder=if(mask) {{Text("••••••••",Modifier.clearAndSetSemantics {})}} else null,
        modifier=Modifier.fillMaxWidth().onFocusChanged {
            val previous=keyFocused
            keyFocused=it.isFocused
            if(previous && !keyFocused) save()
        }.semantics {if(mask) stateDescription="API key saved"},
        isError=keyError!=null,supportingText=keyError?.let {error -> {Text(error)}},
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,imeAction=ImeAction.Done),
        onKeyboardAction={focus.clearFocus();save()},
        inputTransformation=InputTransformation.maxLength(2048),textObfuscationMode=TextObfuscationMode.Hidden)
    Text(when {
        status==LiveTaskSettingsStatus.UNCHANGED -> "Task service saved."
        (urlError!=null || modelError!=null || keyError!=null) && voice.taskEndpoint!=null ->
            "Your last saved task service is unchanged."
        urlError!=null || modelError!=null || keyError!=null -> "Changes aren’t saved yet."
        else -> "Valid settings save when you finish editing."
    })
    if(voice.taskEndpoint!=null) TextButton(onClick={
        key.clearText()
        url=""
        model=""
        edited=false
        voice.clearTaskSettings()
    }) {Text("Remove task API settings and key")}
}

@Composable
internal fun LiveVoiceDialogs(voice:PocketLiveVoice) {
    val activity=LocalActivity.current as? ComponentActivity
    voice.ticketAnchor?.let {anchor ->
        var ticket by remember(anchor) {mutableStateOf("")}
        val submit={
            if(activity!=null && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                LiveVoiceProtocol.validTicket(ticket.trim())) {
                val submitted=ticket.trim()
                ticket=""
                voice.submitTicket(activity,submitted)
            }
        }
        PocketDialog(onDismissRequest=voice::cancelTicket,title={Text("Enter relay ticket")},
            text={OutlinedTextField(value=ticket,onValueChange={ticket=it.take(160)},
                label={Text("One-time relay ticket")},singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,imeAction=ImeAction.Done),
                keyboardActions=KeyboardActions(onDone={submit()}),
                visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())},
            confirmButton={TextButton(onClick=submit,
                enabled=activity!=null && LiveVoiceProtocol.validTicket(ticket.trim())) {Text("Connect")}},
            dismissButton={TextButton(onClick=voice::cancelTicket){Text("Cancel")}})
    }
    voice.notice?.let { notice ->
        val context=LocalContext.current
        PocketDialog(onDismissRequest=voice::dismissNotice,title={Text("Live Voice")},
            text={Text(notice)},confirmButton={TextButton(onClick=voice::dismissNotice){Text("OK")}},
            dismissButton={
                if(voice.diagnosticText().isNotEmpty()) TextButton(onClick={copyLiveDiagnostics(context,voice.diagnosticText())}) {
                    Text("Copy diagnostics")
                }
            })
    }
}

private fun copyLiveDiagnostics(context:Context,report:String) {
    if(report.isEmpty()) return
    val copied=runCatching {
        val clipboard=checkNotNull(context.getSystemService(ClipboardManager::class.java))
        val clip=ClipData.newPlainText("Pocket Live Voice diagnostics",report)
        clip.description.extras=PersistableBundle().apply {putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE,true)}
        clipboard.setPrimaryClip(clip)
    }.isSuccess
    if(!copied) Toast.makeText(context,"Could not copy diagnostics.",Toast.LENGTH_SHORT).show()
}

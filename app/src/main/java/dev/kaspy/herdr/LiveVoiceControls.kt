package dev.kaspy.herdr

import android.animation.ValueAnimator
import android.media.AudioDeviceInfo
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

internal enum class LiveVoiceUiPhase {
    IDLE, CONNECTING, LISTENING, SPEAKING;

    val showsCallControls: Boolean get() = this != IDLE
    val canControlAudio: Boolean get() = this == LISTENING || this == SPEAKING
}

@Composable internal fun LiveVoiceToolbarButton(
    enabled:Boolean, phase:LiveVoiceUiPhase, audioLevel:Float, onToggle:()->Unit,
) {
    val active=phase.canControlAudio
    val label=stringResource(when(phase) {
        LiveVoiceUiPhase.IDLE -> R.string.live_voice_start
        LiveVoiceUiPhase.CONNECTING -> R.string.live_voice_cancel
        else -> R.string.live_voice_stop
    })
    val status=stringResource(when(phase) {
        LiveVoiceUiPhase.IDLE -> R.string.live_voice_idle
        LiveVoiceUiPhase.CONNECTING -> R.string.live_voice_connecting
        LiveVoiceUiPhase.LISTENING -> R.string.live_voice_listening
        LiveVoiceUiPhase.SPEAKING -> R.string.live_voice_speaking
    })
    val animate=ValueAnimator.areAnimatorsEnabled()
    val pulse=if(phase==LiveVoiceUiPhase.CONNECTING && animate)
        rememberInfiniteTransition(label="Live voice connecting").animateFloat(
            initialValue=.62f,targetValue=1f,
            animationSpec=infiniteRepeatable(tween(900),RepeatMode.Reverse),
            label="Live voice pulse",
        ).value else 1f
    Surface(
        onClick=onToggle,enabled=enabled,
        shape=CircleShape,color=if(active) Color.White else Color.Transparent,
        modifier=Modifier.size(DockTargetSize).semantics {
            contentDescription=label
            stateDescription=status
            role=Role.Button
        },
    ) {
        Box(contentAlignment=Alignment.Center) {
            if(active) {
                val target=audioLevel.takeIf { it.isFinite() }?.coerceIn(0f,1f) ?: 0f
                val voiceLevel=if(animate) animateFloatAsState(target,tween(110),label="Voice level").value else target
                Canvas(Modifier.size(24.dp)) {
                    val levels=floatArrayOf(.21f,.62f,.91f,.39f,.74f,.21f)
                    for(i in levels.indices) {
                        val x=size.width*(2+4*i)/24f
                        val half=size.height*levels[i]*(.30f + .67f*voiceLevel)/2f
                        drawLine(Color.Black,Offset(x,size.height/2-half),Offset(x,size.height/2+half),
                            strokeWidth=1.9.dp.toPx(),cap=StrokeCap.Round)
                    }
                }
            } else {
                Icon(painterResource(R.drawable.ic_lucid_live_voice),contentDescription=null,
                    tint=Color.White.copy(alpha=if(enabled) pulse else .38f),modifier=Modifier.size(24.dp))
            }
        }
    }
}

@Composable internal fun LiveVoiceAudioControls(voice:PocketLiveVoice) {
    val enabled=voice.phase.canControlAudio && voice.routeIdentity()!=null
    val muted=voice.micMuted
    val muteLabel=stringResource(if(muted) R.string.live_voice_unmute else R.string.live_voice_mute)
    val micStatus=stringResource(if(muted) R.string.live_voice_mic_muted else R.string.live_voice_mic_on)
    Surface(shape=CircleShape,color=if(muted) Color.White else Color.Transparent,
        modifier=Modifier.size(DockTargetSize)
            .toggleable(value=muted,enabled=enabled,role=Role.Switch,onValueChange={voice.toggleMicMuted()})
            .semantics {contentDescription=muteLabel;stateDescription=micStatus}) {
        Box(contentAlignment=Alignment.Center) {
            Icon(painterResource(if(muted) R.drawable.ic_live_voice_mic_muted else R.drawable.ic_terminal_mic),
                contentDescription=null,modifier=Modifier.size(DockGlyphSize),
                tint=if(muted) Color.Black else Color.White.copy(alpha=if(enabled) 1f else .38f))
        }
    }
    LiveVoiceOutputButton(voice,enabled)
}

@Composable private fun LiveVoiceOutputButton(voice:PocketLiveVoice,enabled:Boolean) {
    val outputs=voice.outputs
    var expanded by remember(enabled,voice.routeIdentity()) {mutableStateOf(false)}
    val actual=outputs.devices.firstOrNull {it.id==outputs.activeId}
    val status=if(actual==null) stringResource(R.string.live_voice_output_unavailable) else liveVoiceOutputLabel(actual)
    val label=stringResource(R.string.live_voice_output)
    Box {
        Surface(onClick={expanded=true},enabled=enabled,
            shape=CircleShape,color=Color.Transparent,
            modifier=Modifier.size(DockTargetSize).semantics {
                contentDescription=label
                stateDescription=status
                role=Role.Button
            }) {
            Box(contentAlignment=Alignment.Center) {
                Icon(painterResource(R.drawable.ic_live_voice_speaker),contentDescription=null,
                    tint=Color.White.copy(alpha=if(enabled) 1f else .38f),modifier=Modifier.size(DockGlyphSize))
            }
        }
        DropdownMenu(expanded=expanded && enabled,onDismissRequest={expanded=false},
            modifier=Modifier.heightIn(max=300.dp),containerColor=PocketBlack,
            border=androidx.compose.foundation.BorderStroke(1.dp,PocketOutline)) {
            outputs.devices.forEach {output ->
                val selected=output.id==outputs.activeId
                val state=if(selected) stringResource(R.string.live_voice_output_selected) else null
                DropdownMenuItem(text={Text(liveVoiceOutputLabel(output),color=PocketInk)},
                    modifier=Modifier.semantics {if(state!=null) stateDescription=state},
                    trailingIcon=if(selected) {{Text("✓",color=PocketInk)}} else null,
                    onClick={expanded=false;voice.chooseOutput(output.id)})
            }
            DropdownMenuItem(text={Text(stringResource(R.string.live_voice_output_system),color=PocketInk)},
                onClick={expanded=false;voice.chooseOutput(null)})
        }
    }
}

@Composable private fun liveVoiceOutputLabel(output:LiveVoiceOutput):String {
    val name=lucidSafeDisplay(output.name,64).trim()
    val type=when(output.type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.string.live_voice_output_earpiece
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> R.string.live_voice_output_speaker
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,AudioDeviceInfo.TYPE_HEARING_AID -> R.string.live_voice_output_bluetooth
        AudioDeviceInfo.TYPE_WIRED_HEADSET,AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> R.string.live_voice_output_wired
        AudioDeviceInfo.TYPE_USB_HEADSET,AudioDeviceInfo.TYPE_USB_DEVICE -> R.string.live_voice_output_usb
        else -> R.string.live_voice_output_other
    }
    val label=stringResource(type)
    return if(liveVoiceOutputPriority(output.type)<2 || name.isBlank() || name.equals(label,true)) label
        else stringResource(R.string.live_voice_output_named,name,label)
}

/** The button owns only the current visible route and never defers a request to a successor. */
@Composable internal fun LiveVoiceDockControl(voice:PocketLiveVoice, inputEnabled:Boolean) {
    val context=androidx.compose.ui.platform.LocalContext.current
    val activity=androidx.activity.compose.LocalActivity.current as? androidx.activity.ComponentActivity
    val lifecycle=androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val visible=if(inputEnabled && voice.canStartFromDock) voice.routeIdentity() else null
    val current by androidx.compose.runtime.rememberUpdatedState(visible)
    val gate=androidx.compose.runtime.remember {LiveVoicePermissionGate()}
    fun resumed()=lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    fun startGranted() {
        val foreground=activity ?: return
        gate.claim(current,resumed())?.let {voice.requestStart(foreground,it)}
    }
    val permission=androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { allowed ->
        if(gate.result(allowed,current) && !allowed) voice.reportPermissionDenied()
        if(allowed) startGranted()
    }
    androidx.compose.runtime.DisposableEffect(lifecycle,voice) {
        val observer=androidx.lifecycle.LifecycleEventObserver { _, event ->
            when(event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> startGranted()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            gate.clear()
        }
    }
    // This composition owns only permission requests. The ViewModel retains
    // the actual call and validates its SSH route through Activity recreation.
    androidx.compose.runtime.SideEffect { gate.removeIfChanged(visible) }
    LiveVoiceToolbarButton(visible!=null || voice.phase!=LiveVoiceUiPhase.IDLE,voice.phase,voice.level) {
        if(voice.phase!=LiveVoiceUiPhase.IDLE) {
            gate.clear()
            voice.stop(finish=true)
        } else if(activity!=null && visible!=null && resumed() && voice.routeIdentity()===visible) {
            if(androidx.core.content.ContextCompat.checkSelfPermission(context,android.Manifest.permission.RECORD_AUDIO)==
                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                voice.requestStart(activity,visible)
            } else if(gate.request(visible)) {
                runCatching {permission.launch(android.Manifest.permission.RECORD_AUDIO)}
                    .onFailure {gate.clear();voice.reportPermissionDenied()}
            }
        }
    }
}

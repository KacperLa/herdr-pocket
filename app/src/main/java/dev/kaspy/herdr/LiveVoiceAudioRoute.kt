package dev.kaspy.herdr

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

internal data class LiveVoiceOutput(val id:Int,val type:Int,val name:String)
internal data class LiveVoiceOutputs(val devices:List<LiveVoiceOutput> = emptyList(),val activeId:Int? = null)

/** Invalidates any recording read that overlaps a mute or unmute, not just reads taken while muted. */
internal class LiveVoiceMicGate {
    private val state=AtomicLong()
    fun snapshot()=state.get()
    fun setMuted(muted:Boolean) {
        state.updateAndGet {old -> if((old and 1L != 0L)==muted) old else old+1}
    }
    fun allowsAudio(snapshot:Long)=snapshot and 1L == 0L && snapshot==state.get()
}

internal fun liveVoiceUsesProximity(activeType:Int?,communicationMode:Boolean)=
    activeType==AudioDeviceInfo.TYPE_BUILTIN_EARPIECE && communicationMode

internal fun liveVoiceOutputPriority(type:Int)=when(type) {
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> 0
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> 1
    else -> 2
}

/** Owned by one live session; calls and callbacks are serialized by the engine's audio lock. */
internal class LiveVoiceAudioRoute(
    context:Context,
    private val lock:Any,
    private val onOutputs:(LiveVoiceOutputs)->Unit,
) {
    private val audio=context.getSystemService(AudioManager::class.java)
    private val power=context.getSystemService(PowerManager::class.java)
    private val handler=Handler(Looper.getMainLooper())
    private val executor=Executor {handler.post(it)}
    private var running=false
    private var claimsMode=false
    private var ownsSelection=false
    private var proximity:PowerManager.WakeLock?=null
    private val routeListener=AudioManager.OnCommunicationDeviceChangedListener {refresh()}
    private val modeListener=AudioManager.OnModeChangedListener {refresh()}
    private val devicesListener=object:AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices:Array<out AudioDeviceInfo>)=refresh()
        override fun onAudioDevicesRemoved(removedDevices:Array<out AudioDeviceInfo>)=refresh()
    }

    fun start() {
        val manager=audio ?: return
        running=true
        runCatching {
            if(manager.mode==AudioManager.MODE_NORMAL) {
                manager.mode=AudioManager.MODE_IN_COMMUNICATION
                claimsMode=true
            }
        }
        runCatching {manager.addOnCommunicationDeviceChangedListener(executor,routeListener)}
        runCatching {manager.addOnModeChangedListener(executor,modeListener)}
        runCatching {manager.registerAudioDeviceCallback(devicesListener,handler)}
        refresh()
    }

    fun choose(id:Int?):Boolean {
        val manager=audio ?: return false
        if(!running) return false
        return runCatching {
            if(manager.mode!=AudioManager.MODE_IN_COMMUNICATION) return@runCatching false
            if(id==null) {
                manager.clearCommunicationDevice()
                ownsSelection=false
                true
            } else {
                val output=manager.availableCommunicationDevices.firstOrNull {it.id==id && it.isSink}
                    ?: return@runCatching false
                manager.setCommunicationDevice(output).also {if(it) ownsSelection=true}
            }
        }.getOrDefault(false).also {refresh()}
    }

    private fun refresh() {
        synchronized(lock) {
            val manager=audio ?: return
            if(!running) return
            val devices=runCatching {manager.availableCommunicationDevices.filter(AudioDeviceInfo::isSink)}
                .getOrDefault(emptyList())
            val actual=runCatching {manager.communicationDevice}.getOrNull()
            val inCallMode=runCatching {manager.mode==AudioManager.MODE_IN_COMMUNICATION}.getOrDefault(false)
            updateProximity(liveVoiceUsesProximity(actual?.type,inCallMode))
            onOutputs(LiveVoiceOutputs(devices.sortedWith(compareBy({liveVoiceOutputPriority(it.type)},{it.id}))
                .map {LiveVoiceOutput(it.id,it.type,it.productName?.toString().orEmpty())},actual?.id))
        }
    }

    private fun updateProximity(enabled:Boolean) {
        if(enabled) {
            val manager=power ?: return
            runCatching {
                if(proximity==null && manager.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                    proximity=manager.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,"dev.kaspy.herdr:live_earpiece")
                        .apply {setReferenceCounted(false)}
                }
                // This is a proximity-only lock; the call's foreground service owns CPU lifetime.
                @Suppress("WakelockTimeout")
                if(proximity?.isHeld==false) proximity?.acquire()
            }
        } else runCatching {if(proximity?.isHeld==true) proximity?.release()}
    }

    fun end() {
        if(!running) return
        running=false
        updateProximity(false)
        val manager=audio ?: return
        runCatching {manager.unregisterAudioDeviceCallback(devicesListener)}
        runCatching {manager.removeOnCommunicationDeviceChangedListener(routeListener)}
        runCatching {manager.removeOnModeChangedListener(modeListener)}
        if(ownsSelection) runCatching {manager.clearCommunicationDevice()}
        if(claimsMode) runCatching {manager.mode=AudioManager.MODE_NORMAL}
    }
}

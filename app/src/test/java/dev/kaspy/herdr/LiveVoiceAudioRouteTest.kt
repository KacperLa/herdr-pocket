package dev.kaspy.herdr

import android.media.AudioDeviceInfo
import org.junit.Assert.*
import org.junit.Test

class LiveVoiceAudioRouteTest {
    @Test fun proximityIsOnlyForTheActualPhoneEarpieceInCommunicationMode() {
        assertTrue(liveVoiceUsesProximity(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,true))
        assertFalse(liveVoiceUsesProximity(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,false))
        for(type in listOf(null,AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,AudioDeviceInfo.TYPE_USB_HEADSET)) {
            assertFalse(liveVoiceUsesProximity(type,true))
        }
    }

    @Test fun muteBlocksBufferedAndNewInputAndUnmuteDoesNotReleaseOldFrames() {
        val gate=LiveVoiceMicGate()
        val before=gate.snapshot()
        assertTrue(gate.allowsAudio(before))
        gate.setMuted(true)
        val mutedRead=gate.snapshot()
        assertFalse(gate.allowsAudio(before))
        assertFalse(gate.allowsAudio(mutedRead))
        gate.setMuted(false)
        val fresh=gate.snapshot()
        assertFalse(gate.allowsAudio(before))
        assertFalse(gate.allowsAudio(mutedRead))
        assertTrue(gate.allowsAudio(fresh))
        gate.setMuted(false)
        assertTrue(gate.allowsAudio(fresh))
        assertTrue(LiveVoiceMicGate().allowsAudio(0))
    }

    @Test fun phoneOutputsAreEasyToFindAheadOfNamedAccessories() {
        assertTrue(liveVoiceOutputPriority(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) <
            liveVoiceOutputPriority(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertTrue(liveVoiceOutputPriority(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) <
            liveVoiceOutputPriority(AudioDeviceInfo.TYPE_BLE_HEADSET))
    }
}

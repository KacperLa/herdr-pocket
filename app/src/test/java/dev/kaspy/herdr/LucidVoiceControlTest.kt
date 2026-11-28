package dev.kaspy.herdr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LucidVoiceControlTest {
    @Test fun theAudioSlotSwapsWithoutAddingAControl() {
        assertFalse(LiveVoiceUiPhase.IDLE.showsCallControls)
        assertTrue(LiveVoiceUiPhase.CONNECTING.showsCallControls)
        assertTrue(LiveVoiceUiPhase.LISTENING.showsCallControls)
        assertTrue(LiveVoiceUiPhase.SPEAKING.showsCallControls)
    }
    @Test fun speakerActivationWaitsForTheCallToConnect() {
        assertFalse(LiveVoiceUiPhase.IDLE.canControlAudio)
        assertFalse(LiveVoiceUiPhase.CONNECTING.canControlAudio)
        assertTrue(LiveVoiceUiPhase.LISTENING.canControlAudio)
        assertTrue(LiveVoiceUiPhase.SPEAKING.canControlAudio)
    }
}

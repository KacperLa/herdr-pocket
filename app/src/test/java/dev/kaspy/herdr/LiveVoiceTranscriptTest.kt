package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class LiveVoiceTranscriptTest {
    @Test fun transcriptFragmentsDoNotBypassPromptValidation() {
        val b=LiveVoiceTranscript()
        b.add(LiveVoiceProtocol.Event.InputTranscript("one","Check",100,200))
        b.add(LiveVoiceProtocol.Event.InputTranscript("two"," the result.",200,400))
        b.add(LiveVoiceProtocol.Event.InputTranscript("two","duplicate",200,400))
        assertEquals("Check the result.",b.claim(450)?.request)
        assertNull(b.claim(460))
        assertFalse(LucidVoicePrompt.valid("hello\nenter"))
        assertFalse(LucidVoicePrompt.valid("--help"))
        assertTrue(LucidVoicePrompt.valid("What is in the report?"))
    }
}

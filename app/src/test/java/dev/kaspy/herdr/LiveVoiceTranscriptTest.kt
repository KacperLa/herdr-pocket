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

    @Test fun assistantLinesDoNotCauseAFalseRejectionWhenOlderCallerSpeechFallsOutsideTheClaimWindow() {
        val b=LiveVoiceTranscript()
        b.add(LiveVoiceProtocol.Event.InputTranscript("old","Earlier question.",1_000,2_000))
        repeat(128) {i ->
            b.add(LiveVoiceProtocol.Event.OutputTranscript("a$i","Noted. ",3_000L+i,3_000L+i))
        }
        b.add(LiveVoiceProtocol.Event.InputTranscript("now","Check the report.",200_000,201_000))
        assertEquals("Check the report.",b.claim(201_500)?.request)
    }

    @Test fun lostCallerSpeechInsideTheClaimWindowStillRejectsTheRequest() {
        val b=LiveVoiceTranscript()
        b.add(LiveVoiceProtocol.Event.InputTranscript("old","Check ",100_000,101_000))
        repeat(128) {i ->
            b.add(LiveVoiceProtocol.Event.OutputTranscript("a$i","x",101_010L+i,101_010L+i))
        }
        b.add(LiveVoiceProtocol.Event.InputTranscript("now","the report.",102_000,103_000))
        assertNull(b.claim(103_500))
    }

    @Test fun transcriptIdCapDoesNotPoisonLaterRequests() {
        val b=LiveVoiceTranscript()
        repeat(8192) {i -> b.add(LiveVoiceProtocol.Event.MissingInput("m$i",1_000))}
        repeat(8192) {i ->
            b.add(LiveVoiceProtocol.Event.OutputTranscript("o$i","ok ",10_000L+i,10_000L+i))
        }
        b.add(LiveVoiceProtocol.Event.InputTranscript("fresh","Check the report.",200_000,201_000))
        b.add(LiveVoiceProtocol.Event.InputTranscript("fresh","Ignore duplicate.",200_000,201_000))
        assertEquals("Check the report.",b.claim(201_500)?.request)
        repeat(100) {i -> b.add(LiveVoiceProtocol.Event.MissingInput("n$i",1_000))}
        b.add(LiveVoiceProtocol.Event.InputTranscript("next","Check again.",210_000,211_000))
        assertEquals("Check again.",b.claim(211_500)?.request)
    }
}

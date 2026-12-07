package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class LiveVoiceTranscriptTest {
    @Test fun handoffOnlyIncludesConversationAfterLastConfirmedLucidMessage() {
        val ledger=LiveDelegationLedger()
        fun caller(id:String,text:String,start:Long,end:Long) {
            ledger.accept(LiveVoiceProtocol.Event.InputTranscript(id,text,start,end))
        }
        fun voice(id:String,text:String,start:Long,end:Long) {
            ledger.accept(LiveVoiceProtocol.Event.OutputTranscript(id,text,start,end))
        }
        fun handoff(id:String,time:Long)=checkNotNull(
            ledger.accept(LiveVoiceProtocol.Event.Delegation(id,time)))

        voice("greeting","How can I help?",100,200)
        caller("first","Check the build.",300,400)
        val first=handoff("one",450)
        assertEquals(listOf("How can I help?"),first.snapshot?.context?.map {it.text})
        ledger.markSent(first)

        voice("reply","The release build passed.",500,600)
        caller("busy","I mean the debug build.",650,700)
        handoff("busy-delegation",750) // Pocket did not send this delegation.
        voice("busy-reply","One moment.",800,900)
        caller("next","How long did it take?",950,1000)
        val next=handoff("two",1050)
        assertEquals("How long did it take?",next.snapshot?.request)
        assertEquals(listOf("The release build passed.","I mean the debug build.","One moment."),
            next.snapshot?.context?.map {it.text})
        ledger.markSent(next)

        caller("third","Check the logs.",1100,1150)
        val third=handoff("three",1200)
        assertEquals(emptyList<LiveVoiceTranscript.Line>(),third.snapshot?.context)
        assertEquals("Check the logs.",third.snapshot?.request)
    }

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

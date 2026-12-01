package dev.kaspy.herdr

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveReadbackTest {
    private val foss=LiveVoiceProfile.FOSS_LIVE
    private val gpt=LiveVoiceProfile.GPT_LIVE

    @Test fun fossUsesScalarAndUtf8LimitsWithoutChangingUnicodeOrOrder() {
        val sentence = "First item. Next résumé and 路線."
        val prose = List(200) { sentence }.joinToString(" ")
        val chunks = requireNotNull(LiveReadback.plan(foss,prose))
        assertTrue(chunks.size>1)
        assertTrue(chunks.all(LiveReadback::validFossAppend))
        assertTrue(chunks.all { it.trimEnd().endsWith(".") })
        assertEquals(prose,chunks.joinToString(""))
        assertEquals(1,LiveReadback.plan(foss,"🙂".repeat(2000))?.size)
        val unicodeSentence = "🙂".repeat(1999) + "。"
        assertEquals(listOf(unicodeSentence,unicodeSentence),LiveReadback.plan(foss,unicodeSentence.repeat(2)))
        assertNull(LiveReadback.plan(foss,unicodeSentence.repeat(2) + "A")) // Extra frame + two required separators.
        assertNull(LiveReadback.plan(foss,"🙂".repeat(3999))) // No meaningful split.
        assertNull(LiveReadback.plan(foss,"a".repeat(16001)))
        assertNull(LiveReadback.plan(foss,"broken \ud800"))
    }

    @Test fun fossReservesAcceptedApprovalCommentaryAndItsSeparatorBeforeReadback() {
        val contentBytes=LiveVoiceProtocol.approvalProgressBytes
        val used=checkNotNull(LiveReadback.fossNoticeCost(0,contentBytes))
        assertEquals(contentBytes+1,used)

        val first="🙂".repeat(1999)+"。"
        val secondBytes=LiveReadback.FOSS_TOTAL_UTF8-used-first.toByteArray(Charsets.UTF_8).size-2
        val second="🙂".repeat((secondBytes-3)/4)+"x".repeat((secondBytes-3)%4)+"。"
        assertEquals(listOf(first,second),LiveReadback.plan(foss,first+second,used))
        assertNull(LiveReadback.plan(foss,first+second+"x",used))
        assertNotNull(LiveReadback.plan(foss,first+second+"x"))

        var consumed=used
        while(true) consumed=LiveReadback.fossNoticeCost(consumed,contentBytes) ?: break
        assertTrue(consumed>used)
        assertNotNull(LiveReadback.plan(foss,"🙂".repeat(2000),consumed))
        assertNotNull(LiveReadback.plan(foss,"The task was cancelled.",consumed))
    }

    @Test fun fossChargesBothStopNoticesAndAnApprovalAgainstTheSameReply() {
        val texts=listOf(LucidVoiceLink.STOPPING,LucidVoiceLink.STOP_REQUESTED)
        val approval=checkNotNull(LiveReadback.fossNoticeCost(0,LiveVoiceProtocol.approvalProgressBytes))
        val used=texts.fold(approval) { alreadyUsed, text ->
            checkNotNull(LiveReadback.fossNoticeCost(alreadyUsed,text.toByteArray(Charsets.UTF_8).size))
        }
        assertEquals(approval+texts.sumOf {it.toByteArray(Charsets.UTF_8).size+1},used)
        val first="🙂".repeat(1999)+"。"
        val secondBytes=LiveReadback.FOSS_TOTAL_UTF8-used-first.toByteArray(Charsets.UTF_8).size-2
        val second="🙂".repeat((secondBytes-3)/4)+"x".repeat((secondBytes-3)%4)+"。"
        assertEquals(listOf(first,second),LiveReadback.plan(foss,first+second,used))
        assertNull(LiveReadback.plan(foss,first+second+"x",used))
        assertNotNull(LiveReadback.plan(foss,first+second+"x",approval))
    }

    @Test fun fossPrefersParagraphBoundariesAndOtherwiseKeepsSentencesWhole() {
        val first = "This is a paragraph without a full stop".repeat(30) + "\n\t\n"
        val second = "One complete finding. Another complete finding. ".repeat(20).trimEnd()
        val parts = requireNotNull(LiveReadback.plan(foss,first+second))
        assertEquals(listOf(first,second),parts)

        val intro = "Completed the first check. "
        val long = "X" + "x".repeat(1949) + " Dr. Example confirmed the overall result."
        assertEquals(listOf(intro,long),LiveReadback.plan(foss,intro+long))
        assertNull(LiveReadback.plan(foss,"One ".repeat(501)+"sentence"))
    }

    @Test fun fossDoesNotSplitFencedCodeOrLinks() {
        val first = "The check passed. ".repeat(105) + "\n\n"
        val last = "\n\nThe final step passed."
        for (marker in listOf("```", "~~~")) {
            val fenced = marker+"kotlin\n" + "Code One. Code Two.\n".repeat(30) + marker
            val reply = first + fenced + last
            val parts = requireNotNull(LiveReadback.plan(foss,reply))
            assertEquals(reply,parts.joinToString(""))
            assertTrue(parts.any {fenced in it})
            assertNull(LiveReadback.plan(foss,"prose "+marker+"c".repeat(2100)+marker+" more"))
        }

        val link = "[" + "Linked. Label. ".repeat(40) + "Target](https://example.test)"
        val parts = requireNotNull(LiveReadback.plan(foss,first+link+last))
        assertEquals(first+link+last,parts.joinToString(""))
        assertTrue(parts.any {link in it})
    }

    @Test fun gptLeavesTokenEnforcementToSingleProviderAppend() {
        val text="Unclipped. ".repeat(300).trim()
        assertEquals(listOf(text),LiveReadback.plan(gpt,text))
        val event=JSONObject(requireNotNull(LiveVoiceProtocol.readback(gpt,"id",text,"evt")))
        assertEquals(text,event.getString("content"))
        assertEquals("evt",event.getString("event_id"))
        assertEquals(LiveVoiceProtocol.Event.CommentaryAck("evt"),LiveVoiceProtocol.parse(
            """{"type":"session.commentary.appended","client_event_id":"evt"}"""))
        assertEquals(LiveVoiceProtocol.Event.CommandError("evt"),LiveVoiceProtocol.parse(
            """{"type":"error","error":{"client_event_id":"evt","code":"invalid_content"}}"""))
    }

    @Test fun submitRequiresFreshRouteForEachPartAndNeverResendsUnknownReceipt() = runBlocking {
        val submitted=mutableListOf<String>()
        val parts=listOf("first","second","third")
        val interrupted=LiveReadback.submit(parts,{submitted.isEmpty()}) { part ->
            submitted += part
            LiveReadback.Delivery.ACCEPTED
        }
        assertEquals(listOf("first"),submitted)
        assertEquals(LiveReadback.Outcome(LiveReadback.Delivery.INTERRUPTED,1,3),interrupted)
        submitted.clear()
        val unknown=LiveReadback.submit(parts,{true}) { part ->
            submitted += part
            if(part=="first") LiveReadback.Delivery.ACCEPTED else LiveReadback.Delivery.UNCONFIRMED
        }
        assertEquals(listOf("first","second"),submitted)
        assertEquals(LiveReadback.Outcome(LiveReadback.Delivery.UNCONFIRMED,1,3),unknown)
        submitted.clear()
        assertEquals(LiveReadback.Outcome(LiveReadback.Delivery.ACCEPTED,3,3),
            LiveReadback.submit(parts,{true}) {part->submitted+=part;LiveReadback.Delivery.ACCEPTED})
        assertEquals(parts,submitted)
    }

    @Test fun automaticHandoffStillRequiresFreshCallerInputAndRejectsApprovalLikeAnswers() {
        val prompt="Check the tests"
        assertEquals(LiveHandoffPolicy.Rejection.NO_FRESH_CALLER_INPUT,LiveHandoffPolicy.rejection(false,prompt))
        assertNull(LiveHandoffPolicy.rejection(true,prompt))
        for(answer in listOf("Yes","approve this","2")) {
            assertEquals(answer,LiveHandoffPolicy.Rejection.APPROVAL_LIKE,LiveHandoffPolicy.rejection(true,answer))
        }
        for(invalid in listOf("Go\nnow","-h","x".repeat(4001))) {
            assertEquals(LiveHandoffPolicy.Rejection.INVALID_PROMPT,LiveHandoffPolicy.rejection(true,invalid))
        }
    }

    @Test fun fossNativeAudioMarkerIsNotTextEvidence() {
        val event=LiveVoiceProtocol.parse(
            """{"type":"session.input_transcript.delta","event_id":"evt001","delta":"[Audio input: no transcript]","native_audio":true,"end_ms":200}""")
        assertEquals(LiveVoiceProtocol.Event.MissingInput("evt001",200),event)
        val transcript=LiveVoiceTranscript()
        transcript.add(event)
        assertNull(transcript.claim(201))
    }
}

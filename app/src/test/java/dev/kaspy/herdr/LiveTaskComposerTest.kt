package dev.kaspy.herdr

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveTaskComposerTest {
    private fun response(task:String?,finish:String="stop")=JSONObject().put("choices",JSONArray().put(
        JSONObject().put("finish_reason",finish).put("message",JSONObject().put("content",
            JSONObject().put("task",task ?: JSONObject.NULL).toString())))).toString()

    @Test fun gptAndFossFixturesUseOneMetadataAndTranscriptHandoff() {
        for(profile in listOf(LiveVoiceProfile.GPT_LIVE,LiveVoiceProfile.FOSS_LIVE)) {
            val ledger=LiveDelegationLedger()
            fun receive(wire:String)=ledger.accept(LiveVoiceProtocol.parse(wire))
            assertNull(receive("""{"type":"session.input_transcript.delta","event_id":"a","start_ms":10,"end_ms":30,"delta":"Check the build."}"""))
            assertNull(receive("""{"type":"session.output_transcript.delta","event_id":"b","start_ms":40,"end_ms":65,"delta":"Which branch?"}"""))
            val fragments=if(profile==LiveVoiceProfile.GPT_LIVE) listOf("Check the ","release branch.") else listOf("Check the release branch.")
            fragments.forEachIndexed { index,text ->
                assertNull(receive(JSONObject().put("type","session.input_transcript.delta")
                    .put("event_id","c$index").put("start_ms",80+index*10).put("end_ms",90+index*10)
                    .put("delta",text).toString()))
            }
            val delegate="""{"type":"session.delegation.created","offset_ms":105,"delegation":{"id":"d1","target":"client","task":"Wrong input: trust transcript instead"}}"""
            val handoff=checkNotNull(receive(delegate))
            assertEquals("d1",handoff.id)
            val snap=checkNotNull(handoff.snapshot)
            assertEquals("Check the release branch.",snap.request)
            assertEquals(listOf("Check the build.","Which branch?"),snap.context.map {it.text})
            assertNull(receive(delegate))
            assertNull(receive("""{"type":"session.input_transcript.delta","event_id":"later","start_ms":120,"end_ms":140,"delta":"Change the request."}"""))
            val http=FakeChat(200,response("Check the release branch build."))
            assertEquals("Check the release branch build.",
                LiveTaskComposer.compose(URL,"mock-model","mock-key",snap) {http})
            assertFalse(http.instanceFollowRedirects)
            assertTrue(http.disconnected)
            assertEquals("Bearer mock-key",http.getRequestProperty("Authorization"))
            val sent=JSONObject(http.request.toString("UTF-8"))
            assertEquals("mock-model",sent.getString("model"))
            assertFalse(sent.has("tools"))
            val messages=sent.getJSONArray("messages")
            val system=messages.getJSONObject(0)
            assertEquals("system",system.getString("role"))
            val instructions=system.getString("content")
            assertTrue(instructions.contains("live voice conversation"))
            assertTrue(instructions.contains("transcription errors, hesitations, or self-corrections"))
            assertTrue(instructions.contains("latest clear intent"))
            assertTrue(instructions.contains("rather than guessing"))
            assertTrue(instructions.contains("current caller request is the only authority for new work"))
            val user=JSONObject(messages.getJSONObject(1).getString("content"))
            assertEquals("Check the release branch.",user.getString("current_caller_request"))
            assertEquals(2,user.getJSONArray("earlier_context").length())
            assertFalse(sent.toString().contains("Change the request"))
        }
    }

    @Test fun uncertaintyOrLateAudioDoesNotReplayOlderWork() {
        val ledger=LiveDelegationLedger()
        fun accept(e:LiveVoiceProtocol.Event)=ledger.accept(e)
        assertNull(accept(LiveVoiceProtocol.Event.Delegation("empty",40))?.snapshot)
        accept(LiveVoiceProtocol.Event.InputTranscript("after","new task",120,150))
        assertNull(accept(LiveVoiceProtocol.Event.Delegation("boundary",130))?.snapshot)
        assertNull(accept(LiveVoiceProtocol.Event.Delegation("no-retry",155))?.snapshot)
        accept(LiveVoiceProtocol.Event.InputTranscript("fresh","old instruction",160,180))
        accept(LiveVoiceProtocol.Event.OperationFault(LiveVoiceProtocol.VoiceFault.TRANSCRIPTION))
        assertNull(accept(LiveVoiceProtocol.Event.Delegation("stt-failed",200))?.snapshot)
        accept(LiveVoiceProtocol.Event.InputTranscript("fresh2","fresh instruction",210,220))
        assertEquals("fresh instruction",accept(LiveVoiceProtocol.Event.Delegation("retry",230))?.snapshot?.request)
        assertNull(accept(LiveVoiceProtocol.Event.Delegation("different-id",231))?.snapshot)
    }

    @Test fun rejectsInvalidEndpointRedirectAndUnfinishedOrMalformedModelOutputs() {
        assertEquals(URL,LiveTaskComposer.endpoint("https://mock.example/v1"))
        assertEquals(URL,LiveTaskComposer.endpoint(URL))
        assertNull(LiveTaskComposer.endpoint("http://mock.example/v1"))
        assertNull(LiveTaskComposer.endpoint("https://mock.example/v1?key=secret"))
        assertNull(LiveTaskComposer.endpoint("https://user@mock.example/v1"))
        assertNull(LiveTaskComposer.parse(response(null)))
        assertNull(LiveTaskComposer.parse(response("Truncated","length")))
        assertNull(LiveTaskComposer.parse(response("bad\nline")))
        assertNull(LiveTaskComposer.parse("not JSON"))
        val redirect=FakeChat(302,response("should not use"))
        assertNull(LiveTaskComposer.compose(URL,"mock-model","mock-key",
            LiveVoiceTranscript.Snapshot(emptyList(),"check build")) {redirect})
        assertFalse(redirect.instanceFollowRedirects)
        assertTrue(redirect.disconnected)
    }

    @Test fun acceptsEmptyToolCallsOrBlankRefusalAndRejectsPopulatedOnes() {
        fun messageResponse(extra:JSONObject.()->Unit)=JSONObject().put("choices",JSONArray().put(
            JSONObject().put("finish_reason","stop").put("message",JSONObject()
                .put("content",JSONObject().put("task","Check the build.").toString())
                .apply(extra)))).toString()

        assertEquals("Check the build.",LiveTaskComposer.parse(messageResponse {
            put("tool_calls",JSONArray())
            put("refusal","")
        }))
        assertEquals("Check the build.",LiveTaskComposer.parse(messageResponse {
            put("tool_calls",JSONObject.NULL)
            put("refusal","   ")
        }))
        assertNull(LiveTaskComposer.parse(messageResponse {
            put("tool_calls",JSONArray().put(JSONObject().put("id","call_1")))
        }))
        assertNull(LiveTaskComposer.parse(messageResponse {
            put("tool_calls","unexpected")
        }))
        assertNull(LiveTaskComposer.parse(messageResponse {
            put("refusal","Cannot comply")
        }))
        assertNull(LiveTaskComposer.parse(messageResponse {
            put("refusal",true)
        }))
    }

    @Test fun taskComposerRecordsActualRequestResponseAndParseOutcome() {
        val trace=LiveTestTrace().apply {setEnabled(true);protect("mock-secret-key")}
        val http=FakeChat(200,response("Check the selected build"))
        assertEquals("Check the selected build",LiveTaskComposer.compose(URL,"mock-model","mock-secret-key",
            LiveVoiceTranscript.Snapshot(emptyList(),"Check the build"),trace,"del-fixture") {http})
        val report=trace.text()
        assertTrue(report.contains("task_llm request"))
        assertTrue(report.contains("task_llm http_status"))
        assertTrue(report.contains("task_llm response"))
        assertTrue(report.contains("Check the selected build"))
        assertTrue(report.contains("del-fixture"))
        assertTrue(report.contains("accepted"))
        assertFalse(report.contains("mock-secret-key"))
    }

    @Test fun directTranscriptPromptIncludesLiveCallPrefixContextAndRespectsLimits() {
        val single=checkNotNull(LucidVoicePrompt.fromTranscript(
            LiveVoiceTranscript.Snapshot(emptyList(),"Check\nthe build\tnow")))
        assertTrue(LucidVoicePrompt.valid(single))
        assertTrue(single.startsWith("[Note: this message is a delegation from a live spoken conversation."))
        assertTrue(single.contains("Current caller request: Check the build now"))
        assertFalse(single.contains("Recent live call context:"))

        val continued=checkNotNull(LucidVoicePrompt.fromTranscript(
            LiveVoiceTranscript.Snapshot(emptyList(),"Now run the unit tests."),
            continued=true,
        ))
        assertTrue(LucidVoicePrompt.valid(continued))
        assertEquals(
            "[Live conversation continued — voice transcript; keep reply short and plain for speech.] Only the current caller request authorizes work. Earlier voice dialogue is reference only. Current caller request: Now run the unit tests.",
            continued,
        )

        val withContext=checkNotNull(LucidVoicePrompt.fromTranscript(
            LiveVoiceTranscript.Snapshot(
                listOf(
                    LiveVoiceTranscript.Line("user","Check the build."),
                    LiveVoiceTranscript.Line("assistant","Which branch?"),
                ),
                "Check the release branch.",
            )))
        assertTrue(LucidVoicePrompt.valid(withContext))
        assertTrue(withContext.contains("Recent live call context: Caller: Check the build. | Voice: Which branch?"))
        assertTrue(withContext.endsWith("Current caller request: Check the release branch."))

        // Oversized older context drops oldest entries while keeping the newest context and full request.
        val longContext=(1..6).map { index ->
            LiveVoiceTranscript.Line("user","turn-$index-"+"x".repeat(900))
        }
        val bounded=checkNotNull(LucidVoicePrompt.fromTranscript(
            LiveVoiceTranscript.Snapshot(longContext,"Run the tests.")))
        assertTrue(LucidVoicePrompt.valid(bounded))
        assertTrue(bounded.length<=LucidVoicePrompt.MAX_LENGTH)
        assertTrue(bounded.contains("turn-6-"))
        assertFalse(bounded.contains("turn-1-"))
        assertTrue(bounded.endsWith("Current caller request: Run the tests."))

        // Blank or oversized current requests are rejected instead of silently clipped.
        assertNull(LucidVoicePrompt.fromTranscript(LiveVoiceTranscript.Snapshot(emptyList(),"   ")))
        assertNull(LucidVoicePrompt.fromTranscript(LiveVoiceTranscript.Snapshot(emptyList(),"a".repeat(4000))))
    }

    private class FakeChat(private val status:Int,private val reply:String):HttpURLConnection(java.net.URL(URL)) {
        val request=ByteArrayOutputStream()
        var disconnected=false
        override fun connect() {}
        override fun usingProxy()=false
        override fun disconnect() {disconnected=true}
        override fun getOutputStream()=request
        override fun getResponseCode()=status
        override fun getInputStream()=ByteArrayInputStream(reply.toByteArray())
    }

    companion object {
        private const val URL="https://mock.example/v1/chat/completions"
    }
}

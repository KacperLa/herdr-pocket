package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class LiveTestTraceTest {
    @Test fun optInCorrelatesApiEventsAndDraftsWithoutCredentialsOrAudio() {
        val trace=LiveTestTrace {42}
        val transcript="""{"type":"session.input_transcript.delta","delta":"Check the branch","start_ms":5,"end_ms":10}"""
        trace.inbound(transcript)
        assertEquals("",trace.text())
        trace.setEnabled(true)
        trace.protect("fixture-private-token")
        trace.audio(true,480)
        trace.inbound("""{"type":"session.output_audio.delta","delta":"not-actually-audio"}""")
        trace.inbound(transcript)
        trace.inbound("""{"type":"session.delegation.created","event_id":"e1","delegation":{"id":"d1"}}""")
        trace.outbound("""{"type":"session.commentary.append","delegation_id":"d1","content":"Build checked"}""")
        trace.task("d1","request","""{"model":"bean","messages":[{"content":"Check the branch"}]}""")
        trace.task("d1","response","""{"choices":[{"message":{"content":"Draft with fixture-private-token","reasoning_content":"private reasoning"}}],"authorization":"not-the-configured-secret","usage":{"total_tokens":42}}""",200)
        trace.task("d1","draft",error="accepted")
        val report=trace.text()
        for(value in listOf("session.delegation.created","Check the branch","Build checked","input_audio.append=1",
            "output_audio.delta=1","task_llm request","task_llm response","total_tokens","accepted","d1")) assertTrue(value,report.contains(value))
        for(secret in listOf("fixture-private-token","not-the-configured-secret","not-actually-audio","private reasoning"))
            assertFalse(secret,report.contains(secret))
        trace.setEnabled(false)
        assertEquals("",trace.text())
    }

    @Test fun limitsHistoryAndDoesNotExposeMalformedPayload() {
        val trace=LiveTestTrace()
        trace.setEnabled(true)
        trace.inbound("unparseable private input")
        assertFalse(trace.text().contains("unparseable private input"))
        repeat(20) {trace.outbound("""{"type":"sample","content":"${"x".repeat(60_000)}"}""")}
        assertTrue(trace.text().contains("Older records dropped"))
        assertTrue(trace.text().contains("[truncated]"))
        assertTrue(trace.text().length<246_000)
    }
}

package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class LiveDiagnosticsTest {
    @Test fun logsOnlyAllowlistedEventsAndBoundsTheBuffer() {
        var now=0L
        val trace=LiveDiagnostics {now++}
        trace.call(LiveVoiceProfile.FOSS_LIVE)
        assertTrue(trace.text().contains("call_start profile=foss_live"))
        repeat(110) {trace.event(LiveDiagnostics.Event.CALL_READY)}
        trace.event(LiveDiagnostics.Event.LUCID_OPERATION_FAILED)
        val report=trace.text()
        assertEquals(97,report.lineSequence().count())
        assertFalse(report.contains("call_start"))
        assertTrue(report.contains("lucid_operation_failed"))
    }
}

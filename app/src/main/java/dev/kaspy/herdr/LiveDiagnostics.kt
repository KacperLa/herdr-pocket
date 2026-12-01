package dev.kaspy.herdr

import java.util.Locale

/**
 * Copyable, process-local diagnostics. Callers cannot add free-form strings:
 * the buffer only receives fixed enum values, flags and bounded counts.
 */
internal class LiveDiagnostics(private val clock:()->Long={System.nanoTime()/1_000_000}) {
    enum class Event {
        KEY_UNLOCK_FAILED,
        PROGRESS_ATTEMPTED, PROGRESS_ACCEPTED, PROGRESS_REJECTED, PROGRESS_WRITE_FAILED,
        LIVE_ENDPOINT_CLOSED, LIVE_TRANSPORT_ENDED, LIVE_PROTOCOL_FAILURE, LIVE_SOCKET_FAILURE,
        LIVE_SOCKET_TIMEOUT, LIVE_SOCKET_EOF, LIVE_RECEIVE_FAILURE,
        LIVE_CAPTURE_OR_WRITE_FAILURE, LIVE_PLAYBACK_FAILURE, LIVE_PLAYBACK_BACKPRESSURE,
        LIVE_OUTPUT_SWITCH_REQUESTED, LIVE_OUTPUT_CHANGED, LIVE_OUTPUT_SWITCH_REJECTED,
        CALL_START, CALL_READY, CALL_END, LIVE_ERROR,
        DELEGATION, DELEGATION_BUSY, TASK_DRAFT_UNAVAILABLE, LUCID_TIMEOUT, LUCID_OPERATION_FAILED,
        DELEGATION_SUBMIT_ATTEMPTED, LUCID_REPLY_VERIFIED, LUCID_REPLY_UNVERIFIED, LUCID_REPLY_OUTSIDE_LIMIT,
        RESULT_SHARED, RESULT_NOT_SHARED, LUCID_TASK_CANCELLED, CANCELLATION_SHARED, CANCELLATION_NOT_CONFIRMED,
        LUCID_ENDED_AFTER_TOOL_REJECTION, TOOL_REJECTION_OUTCOME_SHARED, TOOL_REJECTION_OUTCOME_NOT_CONFIRMED,
    }
    private val started=clock()
    private val entries=ArrayDeque<String>()

    @Synchronized fun event(event:Event)=append(event.label())

    @Synchronized fun handoffRejected(reason:LiveHandoffPolicy.Rejection)=
        append("delegation_not_sent","reason="+reason.label())

    @Synchronized fun voiceFault(fault:LiveVoiceProtocol.VoiceFault)=
        append("live_provider_warning","operation="+fault.label())

    @Synchronized fun call(profile:LiveVoiceProfile)=
        append(Event.CALL_START.label(),"profile="+profile.label())

    @Synchronized fun text():String=if(entries.isEmpty()) "" else
        entries.joinToString("\n",prefix="Pocket Live Voice diagnostics v1\n")

    private fun append(vararg parts:String?) {
        if(entries.size==96) entries.removeFirst()
        entries.addLast("+"+(clock()-started).coerceAtLeast(0)+"ms "+parts.filterNotNull().joinToString(" "))
    }

    private fun Enum<*>.label()=name.lowercase(Locale.ROOT)
}

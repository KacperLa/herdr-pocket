package dev.kaspy.herdr

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.CoroutineContext

class LucidVoiceLinkTest {
    private fun frame(type:String,vararg fields:Pair<String,Any>)=
        JSONObject().put("type",type).also {row -> fields.forEach {(key,value)->row.put(key,value)}}

    @Test fun onlyTheCorrelatedHostedTurnCanBeReadBack() = runBlocking {
        val link=LucidVoiceLink()
        var id=""
        val notices=mutableListOf<String>()
        link.bind("one") {request,_ -> id=request;true}
        val result=async(start=CoroutineStart.UNDISPATCHED) {link.submit("Review this",notices::add)}
        link.event(frame("ack","id" to id,"ok" to true))
        link.event(frame("user","id" to id,"text" to "Review this"))
        link.event(frame("progress","title" to "Checking files"))
        link.event(frame("permission"))
        link.event(frame("text","text" to "Verified "))
        link.event(frame("text","text" to "reply"))
        link.event(frame("done","reason" to "end_turn"))
        val completed=checkNotNull(result.await())
        assertEquals("Verified reply",completed.text)
        assertEquals(listOf("Checking files","The agent is waiting for approval in Lucid chat."),notices)
        assertTrue(link.isCurrent(completed))
        link.event(frame("user","text" to "Unrelated TUI turn"))
        assertFalse(link.isCurrent(completed))
    }

    @Test fun overlapAndDisconnectNeverShareUnverifiedText() = runBlocking {
        val link=LucidVoiceLink()
        var id=""
        fun bind()=link.bind("instance"){request,_ -> id=request;true}
        bind()
        val first=async(start=CoroutineStart.UNDISPATCHED) {link.submit("First") {}}
        link.event(frame("ack","id" to id,"ok" to true))
        link.event(frame("user","id" to "other","text" to "First"))
        link.event(frame("text","text" to "Not ours"))
        link.event(frame("done","reason" to "end_turn"))
        assertNull(first.await())
        bind()
        val second=async(start=CoroutineStart.UNDISPATCHED) {link.submit("Second") {}}
        link.unbind()
        assertNull(second.await())
    }

    @Test fun confirmedTurnSurvivesTenSimulatedMinutes() = runBlocking {
        val clock=TurnClock()
        val link=LucidVoiceLink()
        var id=""
        link.bind("instance") {request,_ -> id=request;true}
        val result=async(clock,start=CoroutineStart.UNDISPATCHED) {link.submit("Review this") {}}
        link.event(frame("ack","id" to id,"ok" to true))
        link.event(frame("user","id" to id,"text" to "Review this","seq" to 7L))
        clock.advance(600_000)
        assertTrue(result.isActive)
        link.event(frame("text","text" to "Finished reviewing."))
        link.event(frame("done","reason" to "end_turn"))
        assertEquals("Finished reviewing.",result.await()?.text)
    }

    @Test fun correctionRequiresBothMatchedStopAckAndCancelledEvent() = runBlocking {
        val clock=TurnClock()
        val link=LucidVoiceLink()
        var promptId=""
        var stopId=""
        var stopSeq=0L
        link.bind("instance",stop={id,seq -> stopId=id;stopSeq=seq;true}) {id,_ -> promptId=id;true}
        assertEquals(LucidVoiceLink.StopOutcome.NO_ACTIVE_TURN,link.stopVoiceTurn())
        val original=async(clock,start=CoroutineStart.UNDISPATCHED) {
            try {
                link.submit("Original") {}
                false
            } catch(_:LucidVoiceLink.TurnStopped) { true }
        }
        link.event(frame("ack","id" to promptId,"ok" to true))
        link.event(frame("user","id" to promptId,"text" to "Original","seq" to 12L))
        val stop=async(clock,start=CoroutineStart.UNDISPATCHED) {link.stopVoiceTurn()}
        assertEquals(12L,stopSeq)
        link.event(frame("ack","id" to "wrong-id","ok" to true))
        link.event(frame("done","reason" to "cancelled"))
        assertTrue(original.await())
        assertFalse(stop.isCompleted)
        link.event(frame("ack","id" to stopId,"ok" to true))
        assertEquals(LucidVoiceLink.StopOutcome.STOPPED,stop.await())
        val replacement=async(clock,start=CoroutineStart.UNDISPATCHED) {link.submit("Replacement") {}}
        link.event(frame("ack","id" to promptId,"ok" to true))
        link.event(frame("user","id" to promptId,"text" to "Replacement","seq" to 14L))
        link.event(frame("text","text" to "Fresh reply"))
        link.event(frame("done","reason" to "end_turn"))
        assertEquals("Fresh reply",replacement.await()?.text)
    }

    @Test fun controlsRejectUnrelatedCommandsAndApprovals() {
        assertEquals(LiveTaskControl.Stop,LiveTaskControl.parse("Stop the current task."))
        assertEquals(LiveTaskControl.Correct("check staging"),LiveTaskControl.parse("Actually, check staging instead."))
        assertNull(LiveTaskControl.parse("Cancel the subscription"))
        assertNull(LiveTaskControl.parse("Yes, approve"))
        assertNull(LiveTaskControl.parse("Don't stop the task"))
    }

    @OptIn(InternalCoroutinesApi::class)
    private class TurnClock:CoroutineDispatcher(),Delay {
        private var now=0L
        private val timers=mutableListOf<Pair<Long,Runnable>>()
        override fun isDispatchNeeded(context:CoroutineContext)=false
        override fun dispatch(context:CoroutineContext,block:Runnable)=block.run()
        override fun invokeOnTimeout(timeMillis:Long,block:Runnable,context:CoroutineContext):DisposableHandle {
            val entry=(now+timeMillis) to block
            timers.add(entry)
            return DisposableHandle {timers.remove(entry)}
        }
        override fun scheduleResumeAfterDelay(timeMillis:Long,continuation:CancellableContinuation<Unit>) {
            error("Unexpected delay; this clock only schedules timeouts")
        }
        fun advance(ms:Long) {
            val target=now+ms
            while(true) {
                val next=timers.minByOrNull {it.first}?.takeIf {it.first<=target} ?: break
                now=next.first
                timers.remove(next)
                next.second.run()
            }
            now=target
        }
    }

    @Test fun dictationPreservesTheDraftAndDoesNotSendBlankSpeech() {
        assertEquals("typed first after",lucidDictationDraft("typed first","  after "))
        assertEquals("typed first after",lucidDictationDraft("typed first ","after"))
        assertNull(lucidDictationDraft("typed","  "))
    }
}

package dev.kaspy.herdr

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.CoroutineContext

class LucidVoiceLinkTest {
    private fun frame(type:String,vararg fields:Pair<String,Any>)=
        JSONObject().put("type",type).also {row -> fields.forEach {(key,value)->row.put(key,value)}}

    @Test fun confirmReceiptBeforeTurnCompletesAndNotOnAckAlone() = runBlocking {
        val link=LucidVoiceLink()
        var id=""
        var confirmed=0
        link.bind("one") {request,_ -> id=request;true}
        val result=async(start=CoroutineStart.UNDISPATCHED) {
            link.submit("Review this",onConfirmed={confirmed++}) {}
        }
        link.event(frame("ack","id" to id,"ok" to true))
        kotlinx.coroutines.yield()
        assertEquals(0,confirmed)
        link.event(frame("user","id" to id,"text" to "Review this"))
        kotlinx.coroutines.yield()
        assertEquals(1,confirmed)
        assertFalse(result.isCompleted)
        link.unbind()
        assertNull(result.await())
    }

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

    @Test fun onlyLucidCancelledEventStopsReadbackEvenWhenApprovalIsPending() = runBlocking {
        val link=LucidVoiceLink()
        var promptId=""
        val progress=mutableListOf<String>()
        link.bind("instance") {id,_ -> promptId=id;true}
        val original=async(start=CoroutineStart.UNDISPATCHED) {
            try {
                link.submit("Original",progress::add)
                false
            } catch(_:LucidVoiceLink.TurnStopped) { true }
        }
        link.event(frame("ack","id" to promptId,"ok" to true))
        link.event(frame("user","id" to promptId,"text" to "Original","seq" to 12L))
        link.event(frame("permission"))
        link.event(frame("text","text" to "Unfinished reply"))
        link.event(frame("ack","id" to "button-stop-id","ok" to true))
        assertEquals(listOf(LucidVoiceLink.APPROVAL_PROGRESS),progress)
        assertFalse(original.isCompleted)
        link.event(frame("done","reason" to "cancelled"))
        link.event(frame("progress","title" to "Late progress"))
        link.event(frame("done","reason" to "cancelled"))
        assertTrue(original.await())
        assertEquals(listOf(LucidVoiceLink.APPROVAL_PROGRESS),progress)
    }

    @Test fun stopForTheMatchingVoiceTurnKeepsTheReplyWhenLucidFinishesAnyway() = runBlocking {
        val link=LucidVoiceLink()
        var id=""
        val progress=mutableListOf<String>()
        link.bind("instance") {request,_ -> id=request;true}
        val result=async(start=CoroutineStart.UNDISPATCHED) {link.submit("Review this",progress::add)}
        link.event(frame("ack","id" to id,"ok" to true))
        link.stopRequested(12L)
        link.event(frame("user","id" to id,"text" to "Review this","seq" to 12L))
        link.stopRequested(11L)
        assertFalse(result.isCompleted)
        assertTrue(progress.isEmpty())
        link.stopRequested(12L)
        assertEquals(listOf(LucidVoiceLink.STOPPING),progress)
        assertFalse(result.isCompleted)
        link.event(frame("progress","title" to "Late progress"))
        link.event(frame("text","text" to "Late result"))
        link.event(frame("done","reason" to "end_turn"))
        assertEquals("Late result",result.await()?.text)
        assertEquals(listOf(LucidVoiceLink.STOPPING,"Late progress"),progress)
    }

    @Test fun stopConfirmedWithinTheTimeoutCancelsTheVoiceTurn() = runBlocking {
        val link=LucidVoiceLink()
        var id=""
        val progress=mutableListOf<String>()
        link.bind("instance") {request,_ -> id=request;true}
        val result=async(start=CoroutineStart.UNDISPATCHED) {
            try {
                link.submit("Review this",progress::add)
                false
            } catch(_:LucidVoiceLink.TurnStopped) { true }
        }
        link.event(frame("ack","id" to id,"ok" to true))
        link.event(frame("user","id" to id,"text" to "Review this","seq" to 12L))
        link.stopRequested(12L)
        assertEquals(listOf(LucidVoiceLink.STOPPING),progress)
        assertFalse(result.isCompleted)
        link.event(frame("text","text" to "Unfinished reply"))
        link.event(frame("done","reason" to "cancelled"))
        link.event(frame("text","text" to "After cancel"))
        link.event(frame("progress","title" to "After cancel"))
        assertTrue(result.await())
        assertEquals(listOf(LucidVoiceLink.STOPPING),progress)
    }

    @Test fun stopAcknowledgementIsImmediateAndPrecedesTheLaterOutcome() = runBlocking {
        val clock=TurnClock()
        val link=LucidVoiceLink()
        val progress=mutableListOf<String>()
        link.stopRequested(12L)
        var id=""
        link.bind("instance") {request,_ -> id=request;true}
        val result=async(clock,start=CoroutineStart.UNDISPATCHED) {link.submit("Review this",progress::add)}
        link.stopRequested(12L)
        link.event(frame("ack","id" to id,"ok" to true))
        link.stopRequested(12L)
        assertTrue(progress.isEmpty())
        link.event(frame("user","id" to id,"text" to "Review this","seq" to 12L))
        link.stopRequested(11L)
        assertTrue(progress.isEmpty())
        link.stopRequested(12L)
        assertEquals(listOf(LucidVoiceLink.STOPPING),progress)
        clock.advance(10_000)
        assertEquals(listOf(LucidVoiceLink.STOPPING,LucidVoiceLink.STOP_REQUESTED),progress)
        link.event(frame("text","text" to "Finished anyway."))
        link.event(frame("done","reason" to "end_turn"))
        assertEquals("Finished anyway.",result.await()?.text)
        assertEquals(listOf(LucidVoiceLink.STOPPING,LucidVoiceLink.STOP_REQUESTED),progress)
    }

    @Test fun unconfirmedStopUsesHonestWordingAndKeepsALaterResult() = runBlocking {
        val clock=TurnClock()
        val link=LucidVoiceLink()
        var id=""
        val progress=mutableListOf<String>()
        link.bind("instance") {request,_ -> id=request;true}
        val result=async(clock,start=CoroutineStart.UNDISPATCHED) {link.submit("Review this",progress::add)}
        link.event(frame("ack","id" to id,"ok" to true))
        link.event(frame("user","id" to id,"text" to "Review this","seq" to 12L))
        link.stopRequested(12L)
        assertEquals(listOf(LucidVoiceLink.STOPPING),progress)
        assertFalse(result.isCompleted)
        clock.advance(9_999)
        assertEquals(listOf(LucidVoiceLink.STOPPING),progress)
        assertFalse(result.isCompleted)
        clock.advance(1)
        assertEquals(listOf(LucidVoiceLink.STOPPING,LucidVoiceLink.STOP_REQUESTED),progress)
        assertFalse(result.isCompleted)
        link.event(frame("text","text" to "Finished anyway."))
        link.event(frame("done","reason" to "end_turn"))
        assertEquals("Finished anyway.",result.await()?.text)
    }

    @Test fun rejectingAToolKeepsTheTurnOpenUntilLucidReportsItsOutcome() = runBlocking {
        val link=LucidVoiceLink()
        var id=""
        link.bind("instance") {request,_ -> id=request;true}
        val result=async(start=CoroutineStart.UNDISPATCHED) {link.submit("Review this") {}}
        link.event(frame("ack","id" to id,"ok" to true))
        link.event(frame("user","id" to id,"text" to "Review this"))
        link.event(rejectablePermission())
        link.event(frame("permissionResolved","permissionId" to "permission-1","optionId" to "opaque-deny"))
        yield()
        assertFalse(result.isCompleted)
        link.event(frame("text","text" to "Reviewed without that tool."))
        link.event(frame("done","reason" to "end_turn"))
        assertEquals("Reviewed without that tool.",result.await()?.text)
    }

    private fun rejectablePermission()=frame("permission","permissionId" to "permission-1")
        .put("options",org.json.JSONArray().put(JSONObject().put("id","opaque-deny").put("kind","reject_once")))

    @Test fun rejectOnceThenTerminalTurnHasVerifiedOutcomeWithoutReply() = runBlocking {
        for(reason in listOf("end_turn","refusal","agent_error")) {
            val link=LucidVoiceLink()
            var id=""
            link.bind("instance") {request,_ -> id=request;true}
            val result=async(start=CoroutineStart.UNDISPATCHED) {link.submit("Review this") {}}
            link.event(frame("ack","id" to id,"ok" to true))
            link.event(frame("user","id" to id,"text" to "Review this"))
            link.event(rejectablePermission())
            link.event(frame("permissionResolved","permissionId" to "permission-1","optionId" to "opaque-deny"))
            yield()
            assertFalse(result.isCompleted)
            link.event(frame("done","reason" to reason))
            val completion=checkNotNull(result.await())
            assertTrue(link.isCurrent(completion))
            assertNull(completion.text)
        }
    }

    @Test fun automaticCleanupAndUnmatchedOptionsCannotBeReportedAsToolRejection() = runBlocking {
        for(resolution in listOf(
            frame("permissionResolved","permissionId" to "permission-1","optionId" to "opaque-deny","cancelled" to true),
            frame("permissionResolved","permissionId" to "unrelated","optionId" to "opaque-deny"),
            frame("permissionResolved","permissionId" to "permission-1","optionId" to "allow"),
        )) {
            val link=LucidVoiceLink()
            var id=""
            link.bind("instance") {request,_ -> id=request;true}
            val result=async(start=CoroutineStart.UNDISPATCHED) {link.submit("Review this") {}}
            link.event(frame("ack","id" to id,"ok" to true))
            link.event(frame("user","id" to id,"text" to "Review this"))
            link.event(rejectablePermission())
            link.event(resolution)
            link.event(frame("done","reason" to "end_turn"))
            assertNull(result.await())
        }
    }

    @Test fun unconfirmedLucidTurnCannotReportCancellation() = runBlocking {
        val link=LucidVoiceLink()
        link.bind("instance") {_,_->true}
        val result=async(start=CoroutineStart.UNDISPATCHED) {link.submit("Review this") {}}
        link.event(frame("done","reason" to "cancelled"))
        assertNull(result.await())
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

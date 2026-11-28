package dev.kaspy.herdr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class LucidDiscoveryTest {
    @Test fun listingAndAnEarlyTapShareTheSlowInFlightDiscovery() = runBlocking {
        var calls=0
        val gate=CompletableDeferred<LucidDiscovery>()
        val queue=LucidDiscoveryQueue(this) {calls++;gate.await()}
        val transport=Any()
        val listing=queue.request(transport)
        val tap=queue.request(transport)
        assertSame(listing,tap)
        yield()
        assertEquals(1,calls)
        assertFalse(tap.isCompleted)
        val complete=LucidDiscovery.Complete(emptyMap())
        gate.complete(complete)
        assertEquals(LucidPaneResolution.Terminal,tap.await().resolvePane("w1:p2"))
        val retry=queue.request(transport)
        assertNotSame(listing,retry)
        assertEquals(complete,retry.await())
    }

    @Test fun hostSwitchDoesNotReuseThePreviousSocketList() = runBlocking {
        val old=Any()
        val result=LucidDiscovery.Complete(emptyMap())
        val pending=CompletableDeferred<LucidDiscovery>()
        val queue=LucidDiscoveryQueue(this) {if(it===old) pending.await() else result}
        val first=queue.request(old)
        yield()
        assertEquals(result,queue.request(Any()).await())
        assertTrue(first.isCancelled)
    }

    @Test fun onlyTheSelectedSessionAndPaneCanScheduleAnIndexedProbe() {
        val defaultKey="0314dd5f3ea6f171e257" // Same fixture vector as the Node fork.
        val workKey="6e15fbd65966ee9a68e5"
        assertEquals(defaultKey,lucidPaneIndex(null,"w1:p2"))
        assertEquals(workKey,lucidPaneIndex("work","w1:p2"))
        val a="/home/user/.lucid-pocket/p2-${defaultKey}123456789abc.sock"
        val b="/home/user/.lucid-pocket/p2-${workKey}123456789abc.sock"
        assertEquals(defaultKey,lucidIndexedSocketKey(a))
        assertEquals(a,lucidSocketPath("/home/user",a.substringAfterLast('/')))
        val result=LucidDiscovery.Complete(emptyMap(),indexed=mapOf(defaultKey to listOf(a),workKey to listOf(b)))
        assertEquals(LucidPaneResolution.Verify(a),result.resolvePane("w1:p2"))
        assertEquals(LucidPaneResolution.Verify(b),result.resolvePane("w1:p2","work"))
        assertEquals(LucidPaneResolution.Terminal,result.resolvePane("w1:p3"))
        assertTrue(result.advertises("w1:p2","work"))
        assertFalse(result.advertises("w1:p2","other"))
    }

    @Test fun failureOrAmbiguityNeverOpensATerminal() {
        assertEquals(LucidPaneResolution.Retry,LucidDiscovery.Unavailable.resolvePane("w1:p2"))
        assertEquals(LucidPaneResolution.Retry,LucidDiscovery.Complete(emptyMap(),setOf("w1:p2")).resolvePane("w1:p2"))
        val duplicate=LucidDiscovery.Complete(emptyMap(),indexed=mapOf(lucidPaneIndex(null,"w1:p2")!! to listOf("a","b")))
        assertEquals(LucidPaneResolution.Retry,duplicate.resolvePane("w1:p2"))
    }
    @Test fun theSameLivePaneGetsLucidCardActionsInEitherRoster() {
        val pane=TuiLocation("term-a","w1:p2","w1:t1","w1")
        val terminal=CoreSession("term-a","Lucid","live","",null,tuiLocation=pane,isAgent=false)
        val key=checkNotNull(lucidPaneIndex("work",pane.paneId))
        val discovery=LucidDiscovery.Complete(emptyMap(),indexed=mapOf(key to listOf("/indexed.sock")))
        assertTrue(terminal.offersLucidCard(discovery,"work"))
        val card=terminal.withLucidCard(discovery,"work")
        assertTrue(card.isAgent)
        assertEquals("lucid",card.agent)
        assertEquals(pane,card.tuiLocation)
        assertFalse(terminal.offersLucidCard(discovery,"other"))
        assertFalse(terminal.copy(state="closed").offersLucidCard(discovery,"work"))
        assertEquals(terminal,terminal.withLucidCard(discovery,"other"))
    }
}

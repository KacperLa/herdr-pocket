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
        val complete=LucidDiscovery.Complete()
        gate.complete(complete)
        assertEquals(LucidPaneResolution.Terminal,tap.await().resolvePane("w1:p2"))
        val retry=queue.request(transport)
        assertNotSame(listing,retry)
        assertEquals(complete,retry.await())
    }

    @Test fun hostSwitchDoesNotReuseThePreviousSocketList() = runBlocking {
        val old=Any()
        val result=LucidDiscovery.Complete()
        val pending=CompletableDeferred<LucidDiscovery>()
        val queue=LucidDiscoveryQueue(this) {if(it===old) pending.await() else result}
        val first=queue.request(old)
        yield()
        assertEquals(result,queue.request(Any()).await())
        assertTrue(first.isCancelled)
    }

    @Test fun onlyTheSelectedSessionAndPaneCanScheduleAnIndexedProbe() {
        val defaultKey="0314dd5f3ea6f171e257" // Same fixture vector as lucid.
        val workKey="6e15fbd65966ee9a68e5"
        assertEquals(defaultKey,lucidPaneIndex(null,"w1:p2"))
        assertEquals(workKey,lucidPaneIndex("work","w1:p2"))
        val a="/home/user/.lucid-pocket/p2-${defaultKey}.sock"
        val b="/home/user/.lucid-pocket/p2-${workKey}.sock"
        assertEquals(defaultKey,lucidIndexedSocketKey(a))
        assertEquals(a,lucidSocketPath("/home/user",a.substringAfterLast('/')))
        val result=LucidDiscovery.Complete(indexed=mapOf(defaultKey to listOf(a),workKey to listOf(b)))
        assertEquals(LucidPaneResolution.Verify(a),result.resolvePane("w1:p2"))
        assertEquals(LucidPaneResolution.Verify(b),result.resolvePane("w1:p2","work"))
        assertEquals(LucidPaneResolution.Terminal,result.resolvePane("w1:p3"))
        assertTrue(result.advertises("w1:p2","work"))
        assertFalse(result.advertises("w1:p2","other"))
    }

    @Test fun failureOrDuplicateCandidatesNeverOpenATerminal() {
        assertEquals(LucidPaneResolution.Retry,LucidDiscovery.Unavailable.resolvePane("w1:p2"))
        // Duplicate candidates are unreachable with current deterministic names; the >1 branch is defensive.
        val duplicate=LucidDiscovery.Complete(indexed=mapOf(lucidPaneIndex(null,"w1:p2")!! to listOf("a","b")))
        assertEquals(LucidPaneResolution.Retry,duplicate.resolvePane("w1:p2"))
    }
    @Test fun pinEligibilityUsesTheSameAgentClassificationAsTheVisibleCard() {
        val pane=TuiLocation("term-a","w1:p2","w1:t1","w1")
        val terminal=CoreSession("term-a","Lucid","live","",null,tuiLocation=pane,isAgent=false)
        val key=checkNotNull(lucidPaneIndex("work",pane.paneId))
        val indexed=LucidDiscovery.Complete(mapOf(key to listOf("/lucid.sock")))
        val ambiguous=LucidDiscovery.Complete(mapOf(key to listOf("/a.sock","/b.sock")))
        assertTrue(terminal.isRosterAgent(indexed,"work"))
        assertEquals(terminal.address,terminal.withLucidCard(indexed,"work").address)
        assertFalse(terminal.isRosterAgent(indexed,"other"))
        assertFalse(terminal.copy(state="closed").isRosterAgent(indexed,"work"))
        assertFalse(terminal.isRosterAgent(ambiguous,"work"))
        assertFalse(terminal.isRosterAgent(LucidDiscovery.Complete(),"work"))
        assertTrue(terminal.copy(isAgent=true).isRosterAgent(LucidDiscovery.Complete(),"work"))
    }

    @Test fun theSameLivePaneGetsLucidCardActionsInEitherRoster() {
        val pane=TuiLocation("term-a","w1:p2","w1:t1","w1")
        val terminal=CoreSession("term-a","Lucid","live","",null,tuiLocation=pane,isAgent=false)
        val key=checkNotNull(lucidPaneIndex("work",pane.paneId))
        val discovery=LucidDiscovery.Complete(indexed=mapOf(key to listOf("/indexed.sock")))
        assertTrue(terminal.offersLucidCard(discovery,"work"))
        val card=terminal.withLucidCard(discovery,"work")
        assertTrue(card.isAgent)
        assertEquals("lucid",card.agent)
        assertEquals(pane,card.tuiLocation)
        assertFalse(terminal.offersLucidCard(discovery,"other"))
        assertFalse(terminal.copy(state="closed").offersLucidCard(discovery,"work"))
        assertEquals(terminal,terminal.withLucidCard(discovery,"other"))
    }

    @Test fun aRemoteShellSharingPaneIdsIsNotALocalLucidCardOrANewShellCollision() {
        val pane=TuiLocation("term-a","w1:p2","w1:t1","w1")
        val local=CoreSession("term-a","Lucid","live","",null,tuiLocation=pane,isAgent=false)
        val machine=RemoteMachine(
            "0123456789abcdef0123456789abcdef","Build","dev@workbox","workbox","default",
            true,false,RemoteConnection.ONLINE,0)
        val remote=local.copy(address="remote:${machine.id}:term-a",name="shell",remoteMachine=machine)
        val key=checkNotNull(lucidPaneIndex("work",pane.paneId))
        val discovery=LucidDiscovery.Complete(indexed=mapOf(key to listOf("/indexed.sock")))
        assertTrue(local.offersLucidCard(discovery,"work"))
        assertFalse(remote.offersLucidCard(discovery,"work"))
        assertEquals(remote,remote.withLucidCard(discovery,"work"))
        assertFalse(remote.isRosterAgent(discovery,"work"))
        val fresh=TuiLocation("term-new",pane.paneId,pane.tabId,pane.workspaceId)
        assertTrue(conflictsWithLocalShell(local,fresh,newWorkspace=true))
        assertFalse(conflictsWithLocalShell(remote,fresh,newWorkspace=true))
        val otherWorkspace=TuiLocation("term-b","w1:p9","w1:t9",pane.workspaceId)
        assertTrue(conflictsWithLocalShell(local.copy(tuiLocation=otherWorkspace),fresh,newWorkspace=true))
        assertFalse(conflictsWithLocalShell(local.copy(tuiLocation=otherWorkspace),fresh,newWorkspace=false))
    }
}

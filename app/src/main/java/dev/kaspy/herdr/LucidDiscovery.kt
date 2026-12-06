package dev.kaspy.herdr

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope

internal sealed interface LucidDiscovery {
    data class Complete(
        val indexed:Map<String,List<String>> = emptyMap(),
    ):LucidDiscovery {
        fun advertises(paneId:String,session:String?):Boolean =
            indexed[lucidPaneIndex(session,paneId)]?.size==1
    }
    data object Unavailable:LucidDiscovery
}

internal sealed interface LucidPaneResolution {
    data class Chat(val endpoint:LucidAdvertisement):LucidPaneResolution
    data class Verify(val socketPath:String):LucidPaneResolution
    data object Terminal:LucidPaneResolution
    data object Retry:LucidPaneResolution
}

internal fun LucidDiscovery.resolvePane(paneId:String,session:String?=null):LucidPaneResolution = when(this) {
    LucidDiscovery.Unavailable -> LucidPaneResolution.Retry
    is LucidDiscovery.Complete -> {
        val candidates=indexed[lucidPaneIndex(session,paneId)].orEmpty()
        when {
            candidates.size>1 -> LucidPaneResolution.Retry
            candidates.size==1 -> LucidPaneResolution.Verify(candidates.single())
            else -> LucidPaneResolution.Terminal
        }
    }
}

/** Main-thread only. Never share a probe or a result across authenticated transports. */
internal class LucidDiscoveryQueue(private val scope:CoroutineScope,private val lookup:suspend (Any)->LucidDiscovery) {
    private var owner:Any?=null
    private var running:Deferred<LucidDiscovery>?=null

    fun request(transport:Any):Deferred<LucidDiscovery> {
        if(owner===transport) running?.takeUnless {it.isCompleted}?.let {return it}
        else running?.cancel()
        owner=transport
        return scope.async {lookup(transport)}.also {running=it}
    }
}

internal fun CoreSession.offersLucidCard(discovery:LucidDiscovery.Complete,herdrSession:String?):Boolean =
    remoteMachine==null && state=="live" && tuiLocation?.paneId?.let {discovery.advertises(it,herdrSession)}==true

internal fun CoreSession.isRosterAgent(discovery:LucidDiscovery.Complete,herdrSession:String?):Boolean =
    isAgent || offersLucidCard(discovery,herdrSession)

internal fun CoreSession.withLucidCard(discovery:LucidDiscovery.Complete,herdrSession:String?):CoreSession =
    if(!isAgent && isRosterAgent(discovery,herdrSession)) copy(agent="lucid",isAgent=true) else this

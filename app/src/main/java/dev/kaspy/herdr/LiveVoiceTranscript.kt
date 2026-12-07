package dev.kaspy.herdr

internal object LucidVoicePrompt {
    const val MAX_LENGTH=4000
    private const val LIVE_CALL_PREFIX=
        "[Note: this message is a delegation from a live spoken conversation. " +
        "The text is a voice transcript and may contain mis-hearings, hesitations, or later corrections; follow the caller's latest clear intent. " +
        "Your reply will be spoken aloud by a voice model that paraphrases it: answer in plain conversational sentences, keep it short, and avoid markdown, bullet lists, or code blocks when possible.]"
    private const val LIVE_CALL_CONTINUED_PREFIX=
        "[Live conversation continued — voice transcript; keep reply short and plain for speech.]"

    fun valid(text:String)=text.length in 1..MAX_LENGTH && text.trim()==text &&
        !text.startsWith("-") && text.none {it.isISOControl() || it=='\u2028' || it=='\u2029'}

    private const val CONTEXT_RULE="Only the current caller request authorizes work. Earlier voice dialogue is reference only."

    fun fromTranscript(snapshot:LiveVoiceTranscript.Snapshot,continued:Boolean=false):String? {
        val request=LiveVoiceTranscript.normalize(snapshot.request)
        if(request.isEmpty()) return null
        val prefix=if(continued) LIVE_CALL_CONTINUED_PREFIX else LIVE_CALL_PREFIX
        val requestPart="Current caller request: $request"
        val base="$prefix $CONTEXT_RULE $requestPart"
        if(base.length>MAX_LENGTH) return null

        val contextParts=ArrayDeque<String>()
        val contextHeader="Recent live call context: "
        val separator=" | "
        var contextLen=0
        for(line in snapshot.context.asReversed()) {
            val text=LiveVoiceTranscript.normalize(line.text)
            if(text.isEmpty()) continue
            val speaker=if(line.role=="user") "Caller" else "Voice"
            val entry="$speaker: $text"
            val added=entry.length + if(contextParts.isEmpty()) contextHeader.length + 1 else separator.length
            if(base.length + contextLen + added > MAX_LENGTH) break
            contextParts.addFirst(entry)
            contextLen+=added
        }
        val prompt=if(contextParts.isEmpty()) base
            else "$prefix $CONTEXT_RULE $contextHeader${contextParts.joinToString(separator)} $requestPart"
        return prompt.takeIf(::valid)
    }
}

internal class LiveVoiceTranscript {
    data class Line(val role:String,val text:String)
    data class Snapshot(val context:List<Line>,val request:String)
    private data class Fragment(val user:Boolean,val text:String,val start:Long,val end:Long)
    private val fragments=ArrayDeque<Fragment>()
    private val ids=LinkedHashSet<String>()
    private var usedThrough=-1L
    private var sentThrough=-1L
    private var lostInputThrough=-1L
    private var untimedFailure=false

    fun add(event:LiveVoiceProtocol.Event) {
        val (id,fragment)=when(event) {
            is LiveVoiceProtocol.Event.InputTranscript ->
                event.id to Fragment(true,event.text,event.start,event.end)
            is LiveVoiceProtocol.Event.OutputTranscript ->
                event.id to Fragment(false,event.text,event.start,event.end)
            is LiveVoiceProtocol.Event.MissingInput -> {
                if(remember(event.id)) {
                    if(event.end==null) untimedFailure=true
                    else lostInputThrough=maxOf(lostInputThrough,event.end)
                }
                return
            }
            is LiveVoiceProtocol.Event.OperationFault -> {
                untimedFailure=true
                return
            }
            else -> return
        }
        if(!remember(id)) return
        if(fragments.size>=128) {
            val removed=fragments.removeFirst()
            if(removed.user) lostInputThrough=maxOf(lostInputThrough,removed.end)
        }
        fragments.addLast(fragment)
    }

    private fun remember(id:String):Boolean {
        if(!ids.add(id)) return false
        // Forget the oldest id once the set is full. A long call must keep accepting
        // events; refusing them here used to fail every later request.
        if(ids.size>8192) ids.remove(ids.first())
        return true
    }

    // Move the context boundary only for a turn that Lucid confirmed receiving.
    // Rejected or busy Live delegations claim speech but did not deliver context.
    fun markSent(offset:Long) {
        sentThrough=maxOf(sentThrough,offset)
    }

    // Called inline when delegation arrives. Later audio never changes this snapshot.
    fun claim(offset:Long?):Snapshot? {
        val prior=usedThrough
        if(offset==null || offset<=prior) return null
        usedThrough=offset
        val windowStart=maxOf(0L,offset-90_000)
        // Assistant lines share the buffer, so an evicted caller line only rejects this
        // request when that speech can still fall inside the claim window.
        val failed=untimedFailure || (lostInputThrough>prior && lostInputThrough>=windowStart)
        untimedFailure=false
        if(failed || fragments.any {it.user && it.start<offset && it.end>offset}) return null
        val eligible=fragments.filter {it.end<=offset && it.start>=windowStart}
        val fresh=eligible.filter {it.user && it.end>prior}
        if(fresh.isEmpty() || offset-fresh.last().end>45_000L ||
            fresh.any {it.start<prior} || fresh.sumOf {it.text.length}>12_000) return null
        val latest=fresh.last()
        val current=eligible.takeWhile {it!==latest}.plus(latest).takeLastWhile {it.user && it.end>prior}
        val request=normalize(current.joinToString("") {it.text}).takeIf {it.isNotBlank()} ?: return null
        val context=mutableListOf<Line>()
        for(f in eligible.takeWhile {it!==current.first()}) {
            if(f.end<=sentThrough || f.start<sentThrough) continue
            val role=if(f.user) "user" else "assistant"
            if(context.lastOrNull()?.role==role) {
                val previous=context.removeAt(context.lastIndex)
                context+=Line(role,(previous.text+f.text).takeLast(1500))
            } else context+=Line(role,f.text.takeLast(1500))
        }
        return Snapshot(context.takeLast(6).map {it.copy(text=normalize(it.text))},request)
    }

    companion object {
        private val spacing=Regex("[\\p{Cc}\\s\\u2028\\u2029]+")
        fun normalize(text:String)=text.replace(spacing," ").trim()
    }
}


/** The call owns one serial ledger for either provider, discarded when it ends. */
internal class LiveDelegationLedger {
    data class Handoff(val id:String,val snapshot:LiveVoiceTranscript.Snapshot?,val offset:Long?)
    private val timeline=LiveVoiceTranscript()
    private val reserved=HashSet<String>()

    fun accept(event:LiveVoiceProtocol.Event):Handoff? {
        if(event !is LiveVoiceProtocol.Event.Delegation) {
            timeline.add(event)
            return null
        }
        if(reserved.size>=512 || !reserved.add(event.id)) return null
        return Handoff(event.id,timeline.claim(event.offset),event.offset)
    }

    fun markSent(handoff:Handoff) {
        if(handoff.snapshot!=null) handoff.offset?.let(timeline::markSent)
    }
}

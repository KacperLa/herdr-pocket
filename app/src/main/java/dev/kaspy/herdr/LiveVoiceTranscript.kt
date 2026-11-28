package dev.kaspy.herdr

internal object LucidVoicePrompt {
    fun valid(text:String)=text.length in 1..4000 && text.trim()==text &&
        !text.startsWith("-") && text.none {it.isISOControl() || it=='\u2028' || it=='\u2029'}
}

/** The server sends timed fragments, not a complete utterance or a ready-to-send task. */
internal class LiveVoiceTranscript {
    private data class Fragment(val eventId:String,val text:String,val start:Long,val end:Long)
    private val fragments=ArrayDeque<Fragment>()
    private var usedThrough=-1L

    fun add(event:LiveVoiceProtocol.Event.InputTranscript) {
        if(event.end<=usedThrough || fragments.any {it.eventId==event.id}) return
        if(fragments.size>=128) fragments.removeFirst()
        fragments.addLast(Fragment(event.id,event.text,event.start,event.end))
    }

    fun draft(offset:Long):String {
        val limit=offset+1200
        val request=fragments.filter {it.end in (usedThrough+1)..limit && it.start>=maxOf(0,offset-45_000)}
        if(request.isNotEmpty()) usedThrough=request.maxOf {it.end}
        while(fragments.firstOrNull()?.end?.let {it<=usedThrough}==true) fragments.removeFirst()
        return request.joinToString("") {it.text}
            .replace(Regex("[\\p{Cc}\\s]+")," ").trim().take(4000)
    }
}

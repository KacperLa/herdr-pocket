package dev.kaspy.herdr

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Opt-in, bounded, in-memory test data. Never writes to Logcat or uploads. */
internal class LiveTestTrace(private val clock:()->Long={System.nanoTime()/1_000_000}) {
    @Volatile var enabled=false
        private set
    private val started=clock()
    private val rows=ArrayDeque<String>()
    private val credentials=mutableSetOf<String>()
    private var retained=0
    private var dropped=0
    private var frameIn=0L
    private var frameOut=0L
    private var bytesIn=0L
    private var bytesOut=0L

    @Synchronized fun setEnabled(value:Boolean) {
        enabled=value
        clear()
        credentials.clear()
    }

    @Synchronized fun clear() {
        rows.clear()
        retained=0
        dropped=0
        frameIn=0
        frameOut=0
        bytesIn=0
        bytesOut=0
        // Preserve known redactions if clearing mid-call.
        if(!enabled) credentials.clear()
    }

    @Synchronized fun protect(value:String) {
        if(enabled && value.isNotEmpty()) credentials.add(value)
    }

    fun inbound(payload:String) {
        if(!enabled) return
        val json=runCatching {JSONObject(payload)}.getOrNull()
        if(json?.optString("type")=="session.output_audio.delta") {
            audio(false,(json.opt("delta") as? String)?.length ?: 0)
            return
        }
        record("live","received",json)
    }

    fun outbound(payload:String) {
        if(enabled) record("live","send",runCatching {JSONObject(payload)}.getOrNull())
    }

    @Synchronized fun audio(outgoing:Boolean,bytes:Int) {
        if(!enabled) return
        if(outgoing) {
            frameOut++
            bytesOut+=bytes
        } else {
            frameIn++
            bytesIn+=bytes
        }
    }

    fun task(id:String,stage:String,payload:String?=null,status:Int?=null,error:String?=null) {
        if(!enabled) return
        val body=payload?.let {runCatching {JSONObject(it)}.getOrNull()}
        record("task_llm",stage,JSONObject().put("delegation_id",id)
            .apply {
                status?.let {put("http_status",it)}
                error?.let {put("outcome",it)}
                if(payload!=null) put("body",body ?: JSONObject().put("unparsed_chars",payload.length))
            })
    }

    @Synchronized private fun record(source:String,stage:String,payload:JSONObject?) {
        if(!enabled) return
        flushAudio()
        val safe=payload?.let {sanitize(it,0).toString()} ?: """{"payload":"unavailable or malformed"}"""
        append("+${elapsed()}ms $source $stage "+if(safe.length>MAX_ROW)
            safe.take(MAX_ROW)+" [truncated]" else safe)
    }

    @Synchronized fun text():String {
        if(!enabled) return ""
        flushAudio()
        return buildString {
            appendLine("Pocket Live Voice detailed test trace (may contain private conversation text)")
            if(dropped>0) appendLine("Older records dropped: $dropped")
            rows.forEach {appendLine(it)}
        }
    }

    private fun elapsed()=(clock()-started).coerceAtLeast(0)
    private fun flushAudio() {
        if(frameIn==0L && frameOut==0L) return
        append("+${elapsed()}ms live audio_summary input_audio.append=$frameOut pcm_bytes=$bytesOut output_audio.delta=$frameIn encoded_chars=$bytesIn")
        frameIn=0; frameOut=0; bytesIn=0; bytesOut=0
    }

    private fun append(line:String) {
        while(rows.isNotEmpty() && (retained+line.length>MAX_TRACE || rows.size>=768)) {
            retained-=rows.removeFirst().length
            dropped++
        }
        rows.addLast(line)
        retained+=line.length
    }

    private fun scrub(value:String):String {
        var result=value
        for(secret in credentials.sortedByDescending {it.length}) result=result.replace(secret,"[redacted]")
        return TOKEN.replace(result,"[redacted]")
    }

    private fun sanitize(value:Any,depth:Int):Any {
        if(depth>20) return "[depth limit]"
        return when(value) {
            is JSONObject -> JSONObject().also {out ->
                for(key in value.keys()) {
                    val field=key.lowercase(Locale.ROOT).filter {it.isLetterOrDigit()}
                    val secret=field in setOf("audio","pcm","authorization","headers","password","secret",
                        "apikey","key","bearer","credential","credentials","ticket","clientsecret","cookie",
                        "accesstoken","refreshtoken","sessiontoken","token","sdp","reasoning","reasoningcontent")
                    out.put(scrub(key),if(secret) "[redacted]" else sanitize(value.opt(key) ?: JSONObject.NULL,depth+1))
                }
            }
            is JSONArray -> JSONArray().also {out ->
                for(i in 0 until value.length()) out.put(sanitize(value.opt(i) ?: JSONObject.NULL,depth+1))
            }
            is String -> scrub(value)
            else -> value
        }
    }

    private companion object {
        const val MAX_ROW=48*1024
        const val MAX_TRACE=240*1024
        val TOKEN=Regex("(?i)\\b(?:bearer\\s+[^\\s,\";]+|sk-[a-z0-9_-]{8,}|pocket_[a-z0-9_-]{43})")
    }
}

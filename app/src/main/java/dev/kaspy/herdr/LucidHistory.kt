package dev.kaspy.herdr

import org.json.JSONObject

private const val MAX_REPLY_ROW=48000
private val lucidWhitespace=Regex("\\s+")

/** Combine chunks within the same user turn, without consuming tool, approval, or image rows. */
internal fun appendLucidHistory(history:MutableList<JSONObject>,row:JSONObject) {
    if(row.optString("type")=="done") {
        if(row.optString("reason")=="end_turn") moveFinishedReplyAfterProgress(history)
        history.add(row)
        return
    }
    if(row.optString("type")!="text") {
        if(row.optString("type")!="progress" || row.optString("title").isNotBlank() || row.optString("status").isNotBlank())
            history.add(row)
        return
    }
    val next=row.optString("text")
    if(next.isEmpty()) return
    var precedingText=-1
    for(index in history.indices.reversed()) {
        val event=history[index]
        when(event.optString("type")) {
            "user" -> break
            // A graceful completion can race the final text chunk. A failed or
            // cancelled turn is not eligible for an appended fragment.
            "done" -> if(event.optString("reason")!="end_turn") break
            "text" -> {precedingText=index;break}
        }
    }
    if(precedingText<0) {
        history.add(row)
        return
    }
    val previous=history[precedingText]
    val text=previous.optString("text")
    if(text.length+next.length<=MAX_REPLY_ROW) {
        history[precedingText]=JSONObject().put("type","text").put("seq",previous.optLong("seq"))
            .put("text",text+next).put("continuesReply",previous.optBoolean("continuesReply"))
    } else {
        // Keep very long replies bounded per row, but don't label the continuation as another agent.
        history.add(JSONObject(row.toString()).put("continuesReply",true))
    }
}


// Leave progress, plans, images, and approval rows in their original order.
// At a successful end, place the completed reply after those status events.
private fun moveFinishedReplyAfterProgress(history:MutableList<JSONObject>) {
    val replyIndices=mutableListOf<Int>()
    for(index in history.indices.reversed()) {
        when(history[index].optString("type")) {
            "user","done" -> break
            "text" -> replyIndices.add(index)
        }
    }
    if(replyIndices.isEmpty() || replyIndices.withIndex().all {(i,index)->index==history.lastIndex-i}) return
    val replies=replyIndices.map {history[it]}.asReversed()
    replyIndices.forEach {history.removeAt(it)}
    history.addAll(replies)
}


/** One display line for a progress event. */
internal fun lucidProgressLine(row:JSONObject,max:Int=16_000):String =
    lucidSafeDisplay(listOf(row.optString("title"),row.optString("status"))
        .filter(String::isNotBlank).joinToString(" · "),max)
        .replace(lucidWhitespace," ").trim()

/** Newest nonblank progress line of the current turn, or null at a turn boundary. */
internal fun lucidActivity(history:List<JSONObject>):String? {
    for(row in history.asReversed()) when(row.optString("type")) {
        "user","done" -> return null
        "progress" -> lucidProgressLine(row,240).takeIf(String::isNotEmpty)?.let {return it}
    }
    return null
}

/** Pending approvals in arrival order; a re-delivered ID updates in place. */
internal fun addLucidPermission(pending:MutableList<JSONObject>,row:JSONObject) {
    val id=row.optString("permissionId")
    val index=pending.indexOfFirst {it.optString("permissionId")==id}
    if(index<0) pending.add(row) else pending[index]=row
}

internal fun removeLucidPermission(pending:MutableList<JSONObject>,id:String):Boolean {
    val index=pending.indexOfFirst {it.optString("permissionId")==id}
    if(index<0) return false
    pending.removeAt(index)
    return true
}

/** The pending approval with this ID, or null. */
internal fun lucidPermission(pending:List<JSONObject>,id:String):JSONObject? =
    pending.firstOrNull {it.optString("permissionId")==id}

/** Display-only groups. Wire history, replay, and voice forwarding keep their original events. */
internal sealed interface LucidTranscriptItem {
    data class Event(val row:JSONObject):LucidTranscriptItem
    data class Progress(val firstSeq:Long,val lines:List<String>):LucidTranscriptItem
}

internal fun lucidTranscriptItems(history:List<JSONObject>):List<LucidTranscriptItem> = buildList {
    var firstSeq=0L
    val progress=mutableListOf<String>()
    fun flushProgress() {
        if(progress.isEmpty()) return
        add(LucidTranscriptItem.Progress(firstSeq,progress.toList()))
        progress.clear()
    }
    history.forEach { row ->
        if(row.optString("type")=="progress") {
            val line=lucidProgressLine(row)
            if(line.isNotEmpty()) {
                if(progress.isEmpty()) firstSeq=row.optLong("seq")
                progress.add(line)
            }
        } else {
            flushProgress()
            add(LucidTranscriptItem.Event(row))
        }
    }
    flushProgress()
}

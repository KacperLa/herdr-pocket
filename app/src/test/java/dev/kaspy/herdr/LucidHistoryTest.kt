package dev.kaspy.herdr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LucidHistoryTest {
    private fun frame(seq:Int,type:String,text:String="") =
        JSONObject().put("seq",seq).put("type",type).put("text",text)

    @Test fun interleavedEventsAndLatePunctuationDoNotSplitTheReply() {
        val history=mutableListOf<JSONObject>()
        listOf(frame(1,"user","ok new lines"),frame(2,"text","Hello!\n\nHello"),
            frame(3,"progress").put("title","Tool update"),
            frame(4,"permissionResolved"),frame(5,"done").put("reason","end_turn"),
            frame(6,"text","!")).forEach {appendLucidHistory(history,it)}
        val reply=history.single {it.optString("type")=="text"}
        assertEquals("Hello!\n\nHello!",reply.optString("text"))
        assertEquals(2,reply.optInt("seq"))
        assertEquals(listOf("user","progress","permissionResolved","text","done"),history.map {it.optString("type")})
    }

    @Test fun dontMergeSeparatePromptsAndHideBlankProgress() {
        val history=mutableListOf<JSONObject>()
        listOf(frame(1,"user"),frame(2,"text","One"),frame(3,"progress"),
            frame(4,"user"),frame(5,"text","Two")).forEach {appendLucidHistory(history,it)}
        assertEquals(listOf("One","Two"),history.filter {it.optString("type")=="text"}.map {it.optString("text")})
        assertFalse(history.any {it.optString("type")=="progress"})
    }

    @Test fun activeProgressUpdatesAndResetsAtTurnBoundaries() {
        val progress=frame(2,"progress").put("title","Checking\n files").put("status","running")
        val history=listOf(frame(1,"user"),progress)
        assertEquals("Checking files · running",lucidActivity(history))
        assertEquals("Checking files · running",lucidActivity(history+listOf(frame(3,"text","Partial output"))))
        assertEquals("Checking files · running",lucidActivity(history+listOf(frame(3,"progress"))))
        assertNull(lucidActivity(history+listOf(frame(3,"done"))))
        assertNull(lucidActivity(history+listOf(frame(3,"user"))))
        assertEquals("Reading",lucidActivity(history+listOf(frame(3,"user"),frame(4,"progress").put("title","Reading"))))
    }

    @Test fun longRepliesDontDropTextOrAddAnAgentLabel() {
        val history=mutableListOf<JSONObject>()
        appendLucidHistory(history,frame(1,"text","x".repeat(48000)))
        appendLucidHistory(history,frame(2,"text","!"))
        assertEquals(48000,history.first().optString("text").length)
        assertEquals("!",history.last().optString("text"))
        assertTrue(history.last().optBoolean("continuesReply"))
    }

    @Test fun consecutiveProgressUsesOneStableGroupAndKeepsEachLine() {
        val first=frame(2,"progress").put("title","Reading").put("status","running")
        val second=frame(4,"progress").put("title","Checking")
        val existing=listOf(frame(1,"user"),first)
        val initial=lucidTranscriptItems(existing).last() as LucidTranscriptItem.Progress
        val updates=lucidTranscriptItems(existing+listOf(frame(3,"progress"),second))
        assertEquals(2,updates.size)
        assertEquals(LucidTranscriptItem.Progress(initial.firstSeq,listOf("Reading · running","Checking")),updates.last())
        assertEquals(2L,initial.firstSeq)
    }

    @Test fun messagesPlansApprovalsAndTurnEndKeepProgressGroupsSeparate() {
        val separators=listOf("user","text","plan","permission","permissionResolved","image","done")
        val history=mutableListOf<JSONObject>()
        var seq=1
        history.add(frame(seq++,"progress").put("title","First"))
        separators.forEach {type ->
            history.add(frame(seq++,type,"Message"))
            history.add(frame(seq++,"progress").put("status",type))
        }
        val transcript=lucidTranscriptItems(history)
        assertEquals(separators,transcript.filterIsInstance<LucidTranscriptItem.Event>()
            .map {it.row.optString("type")})
        assertEquals(listOf("First")+separators,transcript.filterIsInstance<LucidTranscriptItem.Progress>()
            .map {it.lines.single()})
        assertEquals(history.size,transcript.size)
    }

    @Test fun pendingApprovalsKeepArrivalOrderIndependentlyOfTheirIds() {
        val pending=mutableListOf<JSONObject>()
        val first=JSONObject().put("permissionId","perm_99").put("title","First")
        val second=JSONObject().put("permissionId","perm_10").put("title","Second")
        addLucidPermission(pending,first)
        addLucidPermission(pending,second)
        assertEquals(listOf("perm_99","perm_10"),pending.map {it.optString("permissionId")})

        val updated=JSONObject().put("permissionId","perm_99").put("title","Updated")
        addLucidPermission(pending,updated)
        assertEquals(2,pending.size)
        assertSame(updated,pending.first())
        assertEquals("Updated",pending.first().optString("title"))

        assertTrue(removeLucidPermission(pending,"perm_99"))
        assertEquals("perm_10",pending.firstOrNull()?.optString("permissionId"))

        assertFalse(removeLucidPermission(pending,"perm_404"))
        assertSame(second,lucidPermission(pending,"perm_10"))
        assertNull(lucidPermission(pending,"perm_99"))
    }
}

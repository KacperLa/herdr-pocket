package dev.kaspy.herdr

import java.io.ByteArrayInputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LucidApprovalCardTest {
    private fun actionable(card:LucidApprovalCardModel):LucidApprovalCardModel.Actionable {
        assertTrue("expected an actionable card, got $card",card is LucidApprovalCardModel.Actionable)
        return card as LucidApprovalCardModel.Actionable
    }

    @Test fun acceptsChoicesWithoutKinds() {
        val card=actionable(readLucidApprovalCard(JSONObject().put("options",
            JSONArray().put(JSONObject().put("id","allow").put("name","Allow")))
            .put("cancelLabel","Cancel")))
        assertEquals(listOf(LucidApprovalOption("allow","Allow","")),card.options)
    }

    @Test fun makesACardWithNoChoicesNonActionable() {
        val card=readLucidApprovalCard(JSONObject().put("type","pendingPermission").put("permissionId","perm-1"))
        assertTrue(card is LucidApprovalCardModel.Unusable)
        assertEquals("",card.title)
        assertEquals("",card.description)
        assertEquals("",card.detail)
        for(options in listOf(JSONArray(),JSONObject.NULL)) {
            val empty=readLucidApprovalCard(JSONObject().put("cancelLabel","Cancel").put("options",options))
            assertTrue("options=$options should not be actionable",empty is LucidApprovalCardModel.Unusable)
        }
    }

    @Test fun aCardWithoutAChoiceListIsNonActionable() {
        val card=readLucidApprovalCard(JSONObject().put("title","Review").put("cancelLabel","Cancel"))
        assertTrue(card is LucidApprovalCardModel.Unusable)
    }

    @Test fun anyChoiceThatCannotBeDisplayedMakesTheWholeCardNonActionable() {
        val broken=listOf(
            JSONArray().put("not an option"),
            JSONArray().put(JSONObject.NULL),
            JSONArray().put(JSONObject().put("name","No id")),
            JSONArray().put(JSONObject().put("id","allow")),
            JSONArray().put(JSONObject().put("id","allow").put("name","  ")),
            JSONArray().put(JSONObject().put("id","allow").put("name",7)),
            JSONArray().put(JSONObject().put("id","allow").put("name","Allow"))
                .put(JSONObject().put("id","reject")),
        )
        broken.forEach { options ->
            val card=readLucidApprovalCard(JSONObject().put("title","Review")
                .put("options",options).put("cancelLabel","Cancel"))
            assertTrue("$options should not be actionable",card is LucidApprovalCardModel.Unusable)
        }
    }

    @Test fun aMissingCancelLabelMakesTheCardNonActionable() {
        val options=JSONArray().put(JSONObject().put("id","allow").put("name","Allow"))
        for(cancel in listOf(null,"",JSONObject.NULL,5)) {
            val row=JSONObject().put("title","Review").put("options",options)
            if(cancel!=null) row.put("cancelLabel",cancel)
            assertTrue("cancelLabel=$cancel",readLucidApprovalCard(row) is LucidApprovalCardModel.Unusable)
        }
    }

    @Test fun rejectsOptionsThatAreNotAList() {
        for(options in listOf("allow",JSONObject().put("id","allow"),12)) {
            val card=readLucidApprovalCard(JSONObject().put("options",options).put("cancelLabel","Cancel"))
            assertTrue("options=$options should not be actionable",
                card is LucidApprovalCardModel.Unusable)
        }
    }

    @Test fun preservesLucidsButtonNamesOrderAndDetailsWithoutInterpretingKinds() {
        val options=JSONArray()
        val names=listOf("Always allow","Reject always","Backend-specific choice")+(0..40).map {"Choice $it"}
        names.forEachIndexed { index,name ->
            options.put(JSONObject().put("id","opaque-$index").put("name",name).put("kind","backend-value"))
        }
        val detail="  literal command\nsecond line  "
        val card=actionable(readLucidApprovalCard(JSONObject().put("title","Review patch")
            .put("description","Changed files").put("detail",detail)
            .put("options",options).put("cancelLabel","Cancel")))
        assertEquals("Review patch",card.title)
        assertEquals("Changed files",card.description)
        assertEquals(detail,card.detail)
        assertEquals(names,card.options.map {it.name})
        assertEquals(List(names.size) {"backend-value"},card.options.map {it.kind})
        assertEquals(names.indices.map {"opaque-$it"},card.options.map {it.id})
        assertEquals("Cancel",card.cancelLabel)
    }

    @Test fun preservesLargeUnicodeApprovalAndReadsFollowingEvent() {
        val detail="界😀".repeat(66_000)
        val payload=JSONObject().put("type","pendingPermission").put("detail",detail)
            .toString().toByteArray(Charsets.UTF_8)
        val header=JSONObject().put("type","largeRecord").put("bytes",payload.size)
        val stream=ByteArrayInputStream(("$header\n").toByteArray()+payload+
            "\n{\"type\":\"synced\",\"seq\":1}\n".toByteArray())
        assertEquals(detail,readLucidChatRecord(stream)?.getString("detail"))
        assertEquals("synced",readLucidChatRecord(stream)?.getString("type"))
    }

    @Test fun rejectsInvalidOrIncompleteLargeRecord() {
        for (size in listOf(400_000, 400_001, 8 * 1024 * 1024 + 1)) {
            val stream=ByteArrayInputStream("{\"type\":\"largeRecord\",\"bytes\":$size}\n{}".toByteArray())
            assertThrows(IOException::class.java) {readLucidChatRecord(stream)}
        }
    }
}

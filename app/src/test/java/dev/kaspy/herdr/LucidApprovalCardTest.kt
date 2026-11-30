package dev.kaspy.herdr

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class LucidApprovalCardTest {
    @Test fun preservesLucidsButtonNamesOrderAndDetailsWithoutInterpretingKinds() {
        val options=JSONArray()
        val names=listOf("Always allow","Reject always","Backend-specific choice")+(0..40).map {"Choice $it"}
        names.forEachIndexed { index,name ->
            options.put(JSONObject().put("id","opaque-$index").put("name",name).put("kind","backend-value"))
        }
        val detail="  literal command\nsecond line  "
        val card=readLucidApprovalCard(JSONObject().put("title","Review patch").put("description","Changed files")
            .put("detail",detail).put("options",options).put("cancelLabel","Cancel"))
        assertEquals("Review patch",card.title)
        assertEquals("Changed files",card.description)
        assertEquals(detail,card.detail)
        assertEquals(names,card.options.map {it.name})
        assertEquals(names.indices.map {"opaque-$it"},card.options.map {it.id})
        assertEquals("Cancel",card.cancelLabel)
    }
}

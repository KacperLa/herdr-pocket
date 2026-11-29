package dev.kaspy.herdr

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HerdrEnvelopeTest {
    @Test fun errorReplyCarriesABoundedCodeAndMessage() {
        val error=HerdrEnvelope.error(HerdrEnvelope.parse(
            """{"error":{"code":"${"c".repeat(100)}","message":"${"m".repeat(600)}"}}"""))!!
        assertEquals(80,error.code.length)
        assertEquals(512,error.message.length)
        val nonText=JSONObject().put("error",JSONObject().put("code","bad").put("message",42))
        assertEquals("bad",HerdrEnvelope.error(nonText)?.code)
        assertEquals("",HerdrEnvelope.error(nonText)?.message)
        assertNull(HerdrEnvelope.error(JSONObject().put("result",JSONObject())))
    }

    @Test fun resultIsLenientForErrorsAndOtherTypes() {
        assertNull(HerdrEnvelope.result(HerdrEnvelope.parse("""{"error":{"code":"boom"}}"""),"agent_list"))
        assertNull(HerdrEnvelope.result(HerdrEnvelope.parse("""{"result":{"type":"pane_list"}}"""),"agent_list"))
        assertNull(HerdrEnvelope.result(null,"agent_list"))
        assertEquals("agent_list",
            HerdrEnvelope.result(HerdrEnvelope.parse("""{"result":{"type":"agent_list"}}"""),"agent_list")?.opt("type"))
    }

    @Test fun snapshotReadsOnlyTheSessionSnapshotResult() {
        val root=HerdrEnvelope.parse(
            """{"result":{"type":"session_snapshot","snapshot":{"agents":[{"terminal_id":"t"}]}}}""")
        assertEquals("t",HerdrEnvelope.snapshot(root)?.getJSONArray("agents")?.getJSONObject(0)?.opt("terminal_id"))
        assertNull(HerdrEnvelope.snapshot(HerdrEnvelope.parse("""{"result":{"type":"agent_list"}}""")))
        assertNull(HerdrEnvelope.snapshot(HerdrEnvelope.parse("""{"error":{"code":"boom"}}""")))
    }

    @Test fun boundedAcceptsAtLimitAndRejectsOverLimit() {
        val rows=JSONArray().put("a").put("b")
        assertSame(rows,HerdrEnvelope.bounded(rows,2))
        assertNull(HerdrEnvelope.bounded(rows,1))
        assertNull(HerdrEnvelope.bounded(null,2))
    }

    @Test fun legacyRootMatchesOnlyTheLegacyMarker() {
        assertNotNull(HerdrEnvelope.legacyRoot(JSONObject().put("pocket_legacy",true)))
        assertNull(HerdrEnvelope.legacyRoot(JSONObject().put("pocket_legacy",false)))
        assertNull(HerdrEnvelope.legacyRoot(JSONObject().put("pocket_legacy","yes")))
        assertNull(HerdrEnvelope.legacyRoot(JSONObject()))
    }
}

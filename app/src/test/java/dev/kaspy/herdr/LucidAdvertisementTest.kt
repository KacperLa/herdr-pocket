package dev.kaspy.herdr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LucidAdvertisementTest {
    private val first="/home/agent/.lucid-pocket/pocket-00000000000000000000.sock"
    private val second="/home/agent/.lucid-pocket/pocket-11111111111111111111.sock"

    @Test fun routeRequiresAnExactLivePane() {
        val ads=uniqueLucidAdvertisements(listOf(
            LucidAdvertisement("w3:pB","OpenCode",first),LucidAdvertisement("w3:pC","Codex",second)))
        val session=CoreSession("terminal","Lucid","live","",null,tuiLocation=TuiLocation("terminal","w3:pB","w3:tN","w3"))
        assertEquals(first,ads["w3:pB"]?.socketPath)
        assertTrue(lucidMatches(session,ads))
        assertTrue(lucidMatches(session.copy(tuiLocation=session.tuiLocation?.copy(paneId="w3:pC")),ads))
        assertFalse(lucidMatches(session.copy(tuiLocation=session.tuiLocation?.copy(paneId="w4:pB")),ads))
        assertFalse(lucidMatches(session.copy(state="closed"),ads))
    }

    @Test fun socketNamesAndDescriptionAreValidated() {
        val name=first.substringAfterLast('/')
        assertEquals(first,lucidSocketPath("/home/agent",name))
        assertNull(lucidSocketPath("/home/../agent",name))
        assertNull(lucidSocketPath("/home/agent","../$name"))
        assertNull(lucidSocketPath("/home/agent","chat.sock"))
        assertNull(lucidSocketPath("/"+ "界".repeat(40),name))
        val row=JSONObject("""{"version":1,"paneId":"w3:pB","label":"Lucid"}""")
        assertEquals(LucidAdvertisement("w3:pB","Lucid",first),parseLucidDescription(row,first))
        assertNull(parseLucidDescription(row.put("paneId","w3:pB;echo bad"),first))
        assertNull(parseLucidDescription(row.put("paneId","w3:pB").put("version",2),first))
    }

    @Test fun noGuessingBetweenTwoSocketsForOnePane() {
        assertTrue(uniqueLucidAdvertisements(listOf(
            LucidAdvertisement("w3:pB","First",first),LucidAdvertisement("w3:pB","Second",second))).isEmpty())
    }
}

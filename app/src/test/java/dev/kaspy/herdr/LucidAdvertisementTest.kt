package dev.kaspy.herdr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LucidAdvertisementTest {
    private val key="00000000000000000000"
    private val name="p2-$key.sock"
    private val first="/home/agent/.lucid-pocket/$name"

    @Test fun registryDirectoryIsValidated() {
        assertEquals("/home/agent/.lucid-pocket",lucidRegistryDir("/home/agent"))
        assertEquals("/home/agent/.lucid-pocket",lucidRegistryDir("/home/agent/"))
        assertNull(lucidRegistryDir("home/agent"))
        assertNull(lucidRegistryDir("/home/../agent"))
        assertNull(lucidRegistryDir("/home/./agent"))
        assertNull(lucidRegistryDir("/home/agent\u0000"))
    }

    @Test fun onlyIndexedSocketNamesAreAccepted() {
        assertEquals(first,lucidSocketPath("/home/agent",name))
        assertEquals(key,lucidIndexedSocketKey(first))
        assertTrue(isLucidRegistrySocketName(name))
        assertNull(lucidSocketPath("/home/agent","../$name"))
        assertNull(lucidSocketPath("/home/agent","chat.sock"))
        assertNull(lucidSocketPath("/home/agent","p2-$key"))
        assertNull(lucidSocketPath("/home/agent","p2-${key.drop(1)}.sock"))
        assertNull(lucidSocketPath("/home/agent","pocket-$key.sock"))
        assertNull(lucidSocketPath("/"+"界".repeat(40),name))
        assertFalse(isLucidRegistrySocketName("pocket-$key.sock"))
    }

    @Test fun descriptionIsValidated() {
        val row=JSONObject("""{"version":1,"paneId":"w3:pB","label":"Lucid"}""")
        assertEquals(LucidAdvertisement("w3:pB","Lucid",first),parseLucidDescription(row,first))
        assertEquals("work",parseLucidDescription(row.put("herdrSession","work"),first)?.herdrSession)
        assertNull(parseLucidDescription(row.put("herdrSession","bad\u0000session"),first))
        assertNull(parseLucidDescription(row.put("herdrSession","work").put("paneId","w3:pB;echo bad"),first))
        assertNull(parseLucidDescription(row.put("paneId","w3:pB").put("version",2),first))
    }
}

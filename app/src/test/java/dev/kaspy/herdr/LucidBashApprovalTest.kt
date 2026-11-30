package dev.kaspy.herdr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LucidBashApprovalTest {
    private fun row(command:Any,cwd:Any)=JSONObject().put("shell",JSONObject()
        .put("command",command).put("cwd",cwd))

    @Test fun preservesTheExactCommandAndWorkingDirectory() {
        val command="  printf 'one'\nprintf 'two'  "
        assertEquals(LucidBashApproval(command,"/work/path with spaces"),
            lucidBashApproval(row(command,"/work/path with spaces")))
    }

    @Test fun refusesMissingAmbiguousOrUnsafePreviewsInsteadOfTruncating() {
        assertNull(lucidBashApproval(JSONObject()))
        assertNull(lucidBashApproval(row(42,"/work")))
        assertNull(lucidBashApproval(row("x".repeat(8001),"/work")))
        assertNull(lucidBashApproval(row("printf '\u202e'","/work")))
        assertNull(lucidBashApproval(row("printf '\r'","/work")))
        assertNull(lucidBashApproval(row("pwd","relative")))
    }
}

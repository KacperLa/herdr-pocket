package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class RemoteLaunchReadyTest {
    private val frame = "\u001b[?2026h\u001b[2J\u001b[?2026l"

    @Test fun aSplitBannerMentioningAPasswordDoesNotBlockTheFirstFrame() {
        val ready = RemoteLaunchReady()
        assertFalse(ready.observe("Use the approved key pass".toByteArray(), stderr = true))
        assertFalse(ready.observe("phrase.\r\nPassword: disabled\r\n".toByteArray(), stderr = true))
        assertEquals("Use the approved key passphrase.\nPassword: disabled", ready.preview())
        assertTrue(ready.observe(frame.toByteArray()))
        assertTrue(ready.frameReady)
    }

    @Test fun rejectionTextIsVisibleButIsNotAFrame() {
        val ready = RemoteLaunchReady()
        assertFalse(ready.observe("Permission denied (".toByteArray()))
        assertFalse(ready.observe("publickey).\r\n".toByteArray()))
        assertEquals("Permission denied (publickey).", ready.preview())
        assertFalse(ready.frameReady)
    }

    @Test fun partialAndCompleteFramesNeverAppearInPreview() {
        val ready = RemoteLaunchReady()
        assertFalse(ready.observe("Welcome".toByteArray()))
        assertFalse(ready.observe("\u001b[?2026h\u001b[2Jpane contents".toByteArray()))
        assertEquals("Welcome", ready.preview())
        assertTrue(ready.observe("\u001b[?2026l".toByteArray()))
        assertTrue(ready.observe("more pane contents".toByteArray()))
        assertEquals("Welcome", ready.preview())
    }

    @Test fun previewIsBoundedAndRenderedWithoutControls() {
        val ready = RemoteLaunchReady()
        assertFalse(ready.observe(("\u001b[31mHi\u001b[0m\u0007\u202E\r\n" + "x".repeat(8000)).toByteArray()))
        assertTrue(ready.preview().startsWith("Hi\nx"))
        assertFalse(ready.preview().contains('\u001b'))
        assertFalse(ready.preview().contains('\u202e'))
        assertTrue(ready.preview().length <= 2048)
        assertTrue(ready.observe(frame.toByteArray()))
    }
}

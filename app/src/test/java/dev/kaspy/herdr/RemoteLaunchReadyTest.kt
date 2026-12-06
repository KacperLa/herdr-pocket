package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class RemoteLaunchReadyTest {
    private val frame = "\u001b[?2026h\u001b[2J\u001b[?2026l"

    @Test fun aSplitPasswordPromptFailsBeforeTheRemoteScreen() {
        val ready = RemoteLaunchReady()
        assertFalse(ready.observe("dev@workbox's passwo".toByteArray()))
        assertFalse(ready.authentication)
        assertFalse(ready.observe("rd: ".toByteArray()))
        assertTrue(ready.authentication)
        assertFalse(ready.frameReady)
        assertFalse(ready.observe(frame.toByteArray()))
        assertFalse(ready.frameReady)
    }

    @Test fun herdrAuthenticationWordingAndHostKeyPromptsStopTheLaunch() {
        assertTrue(authenticationPrompt("Permission denied (publickey)."))
        assertTrue(authenticationPrompt("Permission denied (keyboard-interactive,password)."))
        assertTrue(authenticationPrompt("signing failed: agent refused"))
        assertTrue(authenticationPrompt("Enter passphrase for key '/home/dev/.ssh/id_ed25519': "))
        assertTrue(authenticationPrompt("Are you sure you want to continue connecting (yes/no/[fingerprint])?"))
        assertTrue(authenticationPrompt("Host key verification failed."))
        assertTrue(authenticationPrompt("Verification code:"))
        assertTrue(authenticationPrompt("Authentication failed."))
        assertFalse(authenticationPrompt("debug1: Offering public key"))
        assertFalse(authenticationPrompt("Welcome to the host"))
        val ready = RemoteLaunchReady()
        assertFalse(ready.observe("Permission denied (".toByteArray(), stderr = true))
        assertFalse(ready.authentication)
        assertFalse(ready.observe("publickey).\n".toByteArray(), stderr = true))
        assertTrue(ready.authentication)
        assertFalse(ready.frameReady)
    }

    @Test fun theFirstRemoteRepaintWinsEvenWhenThePaneMentionsAPassword() {
        val ready = RemoteLaunchReady()
        assertFalse(ready.observe("\u001b[?2026h\u001b[2Jenter password: now".toByteArray()))
        assertFalse(ready.authentication)
        assertFalse(ready.frameReady)
        assertTrue(ready.observe("\u001b[?2026l".toByteArray()))
        assertTrue(ready.frameReady)
        assertFalse(ready.authentication)
        assertTrue(ready.observe("password: later".toByteArray()))
        assertFalse(ready.authentication)
    }

    @Test fun oneChunkThatCompletesTheRepaintIsReady() {
        val ready = RemoteLaunchReady()
        assertTrue(ready.observe("\u001b[?2026h\u001b[2Jpassword:\u001b[?2026l".toByteArray()))
        assertTrue(ready.frameReady)
        assertFalse(ready.authentication)
    }
}

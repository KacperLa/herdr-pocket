package dev.kaspy.herdr

import org.junit.Assert.assertEquals
import org.junit.Test

class SshForegroundTest {
    @Test fun refreshesVisibleRosterWithoutReplacingTheLiveTransport() {
        assertEquals(SshForegroundAction.REFRESH,sshForegroundAction(true,true,false,false,false))
        assertEquals(SshForegroundAction.REFRESH,sshForegroundAction(true,true,false,true,false))
        assertEquals(SshForegroundAction.REUSE,sshForegroundAction(true,false,false,true,false))
        assertEquals(SshForegroundAction.REUSE,sshForegroundAction(true,true,true,false,false))
    }

    @Test fun reconnectsOnlyWhenNoConnectionOrAttemptRemainsAndTheUserDidNotDisconnect() {
        assertEquals(SshForegroundAction.RECONNECT,sshForegroundAction(false,true,false,false,false))
        assertEquals(SshForegroundAction.REUSE,sshForegroundAction(false,true,false,true,false))
        assertEquals(SshForegroundAction.REUSE,sshForegroundAction(false,true,false,false,true))
    }
}

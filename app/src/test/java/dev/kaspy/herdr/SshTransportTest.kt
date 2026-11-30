package dev.kaspy.herdr

import com.jcraft.jsch.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SshTransportTest {
    private val pin = PinnedHostKey("SHA256:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0")

    @Test fun configuredSessionCarriesTheSharedSecurityPolicy() {
        val session = session(SshTiming.foreground)

        // Catches policy drift between the terminal and the agent watch transports.
        assertEquals(SshTransport.HOST_KEY_ALGORITHMS, session.getConfig("server_host_key"))
        assertEquals("yes", session.getConfig("StrictHostKeyChecking"))
        assertEquals("publickey", session.getConfig("PreferredAuthentications"))
        assertSame(pin, session.getHostKeyRepository())
    }

    @Test fun eachCallerKeepsItsOwnTiming() {
        val foreground = session(SshTiming.foreground)
        val watch = session(SshTiming.watch)

        // The watcher reconnects on its own, so it waits longer for a connect and tolerates one
        // more unanswered keepalive than the foreground shell.
        assertEquals(2, foreground.serverAliveCountMax)
        assertEquals(3, watch.serverAliveCountMax)
        assertTrue(SshTiming.watch.connectMs > SshTiming.foreground.connectMs)
    }

    @Test fun hostKeyAlgorithmsAcceptRawKeysOnly() {
        val algorithms = session(SshTiming.foreground).getConfig("server_host_key")

        assertFalse("ssh-rsa" in algorithms.split(","))
        assertFalse("ssh-dss" in algorithms.split(","))
        assertFalse(algorithms.contains("-cert-"))
    }

    private fun session(timing: SshTiming): Session =
        SshTransport.newClient().getSession("user", "127.0.0.1", 22)
            .also { SshTransport.configure(it, pin, timing) }
}

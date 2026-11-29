package dev.kaspy.herdr

import com.jcraft.jsch.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class SshTransportTest {
    private val pin = PinnedHostKey("SHA256:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0")

    @Test fun configuredSessionCarriesTheSharedSecurityPolicy() {
        val session = session()

        // Catches policy drift between the terminal and the agent watch transports.
        assertEquals(SshTransport.HOST_KEY_ALGORITHMS, session.getConfig("server_host_key"))
        assertEquals("yes", session.getConfig("StrictHostKeyChecking"))
        assertEquals("publickey", session.getConfig("PreferredAuthentications"))
        assertEquals(SshTransport.KEEPALIVE_INTERVAL_MS, session.getServerAliveInterval())
        assertEquals(SshTransport.KEEPALIVE_COUNT, session.getServerAliveCountMax())
        assertSame(pin, session.getHostKeyRepository())
    }

    @Test fun hostKeyAlgorithmsAcceptRawKeysOnly() {
        val algorithms = session().getConfig("server_host_key")

        assertFalse("ssh-rsa" in algorithms.split(","))
        assertFalse("ssh-dss" in algorithms.split(","))
        assertFalse(algorithms.contains("-cert-"))
    }

    private fun session(): Session =
        SshTransport.newClient().getSession("user", "127.0.0.1", 22).also { SshTransport.configure(it, pin) }
}

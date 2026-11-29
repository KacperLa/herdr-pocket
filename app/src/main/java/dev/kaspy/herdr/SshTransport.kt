package dev.kaspy.herdr

import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session

/** Shared SSH security policy; socket handling and reconnect loops stay with each caller. */
internal object SshTransport {
    const val CONNECT_MS = 8_000
    const val KEEPALIVE_INTERVAL_MS = 15_000
    const val KEEPALIVE_COUNT = 2

    // Raw keys only so the pin covers the negotiated wire key blob; no CA or host-certificate fallback.
    const val HOST_KEY_ALGORITHMS = "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384," +
        "ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256"

    fun newClient(): JSch = JSch()

    @Throws(JSchException::class)
    fun addIdentity(client: JSch, key: ByteArray, passphrase: ByteArray?) {
        client.addIdentity("herdr-pocket", key, null, passphrase)
    }

    /** Safe before connect; callers may still replace the socket factory afterwards. */
    fun configure(session: Session, pin: PinnedHostKey) {
        session.setHostKeyRepository(pin)
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "publickey")
        session.setConfig("server_host_key", HOST_KEY_ALGORITHMS)
        session.setServerAliveInterval(KEEPALIVE_INTERVAL_MS)
        session.setServerAliveCountMax(KEEPALIVE_COUNT)
    }
}

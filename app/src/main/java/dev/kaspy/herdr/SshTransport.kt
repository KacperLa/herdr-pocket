package dev.kaspy.herdr

import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session

/** Connect and keepalive values one transport caller chose. */
internal data class SshTiming(val connectMs: Int, val keepaliveIntervalMs: Int, val keepaliveCountMax: Int) {
    companion object {
        /** Foreground terminal and operations; the user retries explicitly. */
        val foreground = SshTiming(connectMs = 8_000, keepaliveIntervalMs = 15_000, keepaliveCountMax = 2)

        /** Notification watcher; it reconnects on its own, so it waits longer before giving up. */
        val watch = SshTiming(connectMs = 10_000, keepaliveIntervalMs = 15_000, keepaliveCountMax = 3)
    }
}

/** Shared SSH security policy; socket handling, timing and reconnect loops stay with each caller. */
internal object SshTransport {
    // Raw keys only so the pin covers the negotiated wire key blob; no CA or host-certificate fallback.
    const val HOST_KEY_ALGORITHMS = "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384," +
        "ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256"

    fun newClient(): JSch = JSch()

    @Throws(JSchException::class)
    fun addIdentity(client: JSch, key: ByteArray, passphrase: ByteArray?) {
        client.addIdentity("herdr-pocket", key, null, passphrase)
    }

    /** Safe before connect; callers may still replace the socket factory afterwards. */
    fun configure(session: Session, pin: PinnedHostKey, timing: SshTiming) {
        session.setHostKeyRepository(pin)
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "publickey")
        session.setConfig("server_host_key", HOST_KEY_ALGORITHMS)
        session.setServerAliveInterval(timing.keepaliveIntervalMs)
        session.setServerAliveCountMax(timing.keepaliveCountMax)
    }
}

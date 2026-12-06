package dev.kaspy.herdr

/**
 * A remote launch is `herdr --remote <target>`. That nests an SSH session before
 * the remote TUI paints, so the current PTY stays up until the same first frame
 * as a direct attach arrives, or until the nested SSH asks the user to sign in.
 *
 * Pane text is not an authentication prompt. Once the sync block opens, later
 * bytes are only watched for the repaint, including a pane that mentions a password.
 */
internal class RemoteLaunchReady {
    private val frame = TuiAttachFrame()
    private val tail = StringBuilder(TAIL)
    var frameReady = false
        private set
    var authentication = false
        private set

    fun observe(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset, stderr: Boolean = false): Boolean {
        if (count <= 0 || frameReady || authentication) return frameReady
        if (!stderr && frame.observe(bytes, offset, count)) {
            frameReady = true
            return true
        }
        if (frame.insideFrame) return false
        tail.append(String(bytes, offset, count, Charsets.ISO_8859_1))
        if (tail.length > TAIL) tail.delete(0, tail.length - TAIL)
        if (authenticationPrompt(tail.toString())) authentication = true
        return false
    }

    private companion object {
        const val TAIL = 512
    }
}

/** SSH text that means the nested session is waiting on the user instead of painting Herdr. */
internal fun authenticationPrompt(text: String): Boolean {
    val msg = text.lowercase()
    if ("password:" in msg || "passphrase" in msg) return true
    if ("permission denied" in msg &&
        ("publickey" in msg || "keyboard-interactive" in msg || "password" in msg)) return true
    if ("signing failed" in msg && ("sign_and_send_pubkey" in msg || "agent" in msg)) return true
    if ("continue connecting" in msg) return true
    if ("host key verification failed" in msg) return true
    if ("verification code" in msg) return true
    if ("authentication failed" in msg) return true
    return false
}

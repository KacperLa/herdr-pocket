package dev.kaspy.herdr

import java.io.ByteArrayOutputStream

/** Batch SSH is noninteractive. Only Herdr's first frame can make the candidate ready. */
internal class RemoteLaunchReady {
    private val frame = TuiAttachFrame()
    private val banner = ByteArrayOutputStream()
    var frameReady = false
        private set

    fun observe(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset, stderr: Boolean = false): Boolean {
        if (count <= 0 || frameReady) return frameReady
        if (!stderr && frame.observe(bytes, offset, count)) frameReady = true
        if (!frame.hasStarted && banner.size() < MAX_PREVIEW_BYTES)
            banner.write(bytes, offset, minOf(count, MAX_PREVIEW_BYTES - banner.size()))
        return frameReady
    }

    fun preview(): String = banner.toByteArray().toString(Charsets.UTF_8)
        .replace(ansi, "").replace("\r\n", "\n").replace('\r', '\n')
        .filter { it == '\n' || it == '\t' || (!it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt()) }
        .trim()

    private companion object {
        const val MAX_PREVIEW_BYTES = 2048
        // Strip ANSI control strings before showing the remaining plain text.
        val ansi = Regex("""\x1B\][^\x1B\x07]*(?:\x07|\x1B\\)|\x1B\[[0-?]*[ -/]*[@-~]""")
    }
}

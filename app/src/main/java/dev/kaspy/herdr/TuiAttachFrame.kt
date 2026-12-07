package dev.kaspy.herdr

/**
 * A direct Herdr attach is granted with one synchronized-output block that clears
 * the screen and repaints it (even for an empty pane). Raw-mode setup, capability
 * queries and rejected attachments don't emit this.
 *
 * Only the parts Herdr keeps stable are matched: the block opens with \u001b[?2026h,
 * clears with \u001b[2J and completes with \u001b[?2026l. Current releases clear on
 * their first frame because each attach starts a fresh frame encoder, but they
 * reorder the cursor hide and the OSC-8 reset around that clear, so the prologue
 * must not be matched byte for byte.
 *
 * https://github.com/herdrdev/herdr/blob/v0.9.5/src/protocol/render_ansi.rs#L686-L726
 * https://github.com/herdrdev/herdr/blob/v0.9.5/src/client/mod.rs#L1602-L1613
 */
internal class TuiAttachFrame {
    private var startMatch = 0
    private var clearMatch = 0
    private var endMatch = 0
    private var inFrame = false
    private var cleared = false
    private var ready = false

    /** Stop previewing raw output as soon as any synchronized block opens. */
    internal var hasStarted: Boolean = false
        private set

    fun observe(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size-offset): Boolean {
        if (ready) return true
        for (i in offset until offset + count) {
            val value = bytes[i]
            if (!inFrame) {
                startMatch = advance(Start, StartOverlap, startMatch, value)
                if (startMatch == Start.size) {
                    inFrame = true
                    hasStarted = true
                    cleared = false
                    clearMatch = 0
                    endMatch = 0
                }
                continue
            }
            if (!cleared) {
                clearMatch = advance(Clear, ClearOverlap, clearMatch, value)
                cleared = clearMatch == Clear.size
            }
            endMatch = advance(End, EndOverlap, endMatch, value)
            if (endMatch == End.size) {
                if (cleared) {
                    ready = true
                    return true
                }
                // A completed block that never cleared is not the attach repaint;
                // keep watching for the real one.
                inFrame = false
                startMatch = 0
            }
        }
        return false
    }

    private companion object {
        val Start = "\u001b[?2026h".toByteArray(Charsets.US_ASCII)
        val Clear = "\u001b[2J".toByteArray(Charsets.US_ASCII)
        val End = "\u001b[?2026l".toByteArray(Charsets.US_ASCII)
        val StartOverlap = overlap(Start)
        val ClearOverlap = overlap(Clear)
        val EndOverlap = overlap(End)

        fun advance(pattern: ByteArray, overlap: IntArray, prior: Int, value: Byte): Int {
            var n = prior
            while (n > 0 && value != pattern[n]) n = overlap[n-1]
            return if (value == pattern[n]) n+1 else n
        }

        // Stream the matcher across arbitrary SSH packet boundaries without
        // retaining a second copy of the PTY output or copying each packet.
        fun overlap(pattern: ByteArray) = IntArray(pattern.size).also { table ->
            var n = 0
            for (i in 1 until pattern.size) {
                while (n > 0 && pattern[i] != pattern[n]) n = table[n-1]
                if (pattern[i] == pattern[n]) n++
                table[i] = n
            }
        }
    }
}

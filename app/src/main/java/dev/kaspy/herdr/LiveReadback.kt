package dev.kaspy.herdr

import java.text.BreakIterator
import java.util.Locale
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/** Stored replies remain whole. Provider-specific transport limits are applied at submission, never by silent clipping. */
internal object LiveReadback {
    const val FOSS_APPEND_SCALARS = 2_000
    const val FOSS_APPEND_UTF8 = 8_000
    const val FOSS_TOTAL_UTF8 = 16_000

    fun validText(text: String): Boolean =
        text.isNotBlank() && text.codePoints().noneMatch {
            it in 0xD800..0xDFFF || (Character.isISOControl(it) && it != 10 && it != 9)
        }

    fun validFossAppend(text: String): Boolean =
        validText(text) && text.codePointCount(0, text.length) <= FOSS_APPEND_SCALARS &&
            text.toByteArray(Charsets.UTF_8).size <= FOSS_APPEND_UTF8

    fun fossApprovalCost(consumed: Int, contentBytes: Int): Int? {
        val next = consumed + contentBytes + 1
        // Reserve a full readback frame, and therefore room for terminal notices too.
        return next.takeIf { it <= FOSS_TOTAL_UTF8 - FOSS_APPEND_UTF8 - 1 }
    }

    fun plan(profile: LiveVoiceProfile, text: String, fossBytesUsed: Int = 0): List<String>? {
        if (!validText(text)) return null
        if (profile != LiveVoiceProfile.FOSS_LIVE) {
            // The provisioned endpoint owns its 500-token enforcement. Client-side
            // token guesses with an unrelated tokenizer are not authoritative.
            // This bound is only a necessary WebSocket frame constraint.
            return listOf(text).takeIf { text.toByteArray(Charsets.UTF_8).size < LiveVoiceProtocol.MAX_MESSAGE }
        }
        val total = text.toByteArray(Charsets.UTF_8).size
        val remaining = FOSS_TOTAL_UTF8 - fossBytesUsed
        if (total >= remaining) return null
        if (validFossAppend(text)) return listOf(text)

        val boundaries = passageBoundaries(text)
        fun split(preferParagraph: Boolean): List<String>? {
            val parts = ArrayList<String>()
            var start = 0
            while (start < text.length) {
                var end = start
                var scalars = 0
                var bytes = 0
                while (end < text.length && scalars < FOSS_APPEND_SCALARS) {
                    val cp = text.codePointAt(end)
                    val size = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
                    if (bytes + size > FOSS_APPEND_UTF8) break
                    bytes += size
                    scalars++
                    end += Character.charCount(cp)
                }
                if (end < text.length) {
                    val paragraph = if (preferParagraph)
                        (end downTo start + 1).firstOrNull { boundaries[it] == PARAGRAPH }
                    else null
                    end = paragraph ?: ((end downTo start + 1).firstOrNull { boundaries[it] != 0 } ?: return null)
                }
                val part = text.substring(start, end)
                if (!validFossAppend(part)) return null
                parts.add(part)
                start = end
            }
            // FOSS-Live checks for one separator byte on each append, including
            // the first, even though it only stores separators between appends.
            return parts.takeIf { total + parts.size <= remaining }
        }
        // If very small paragraphs create too many frames, use fewer frames while
        // still only cutting at whole-sentence or paragraph boundaries.
        return split(preferParagraph = true) ?: split(preferParagraph = false)
    }

    private const val SENTENCE = 1
    private const val PARAGRAPH = 2
    private val blankLine = Regex("""\n(?:[ \t]*\n)+""")
    private val fencedMarker = Regex("```|~~~")
    private val sentenceEnding = Regex("""[.!?。！？…]["'”’»›)\]}*_`~]*$""")
    private val abbreviation = Regex(
        """\b(?:mr|mrs|ms|mx|dr|prof|sr|jr|st|vs|etc|[a-z])\.$""", RegexOption.IGNORE_CASE
    )
    private val markdown = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()

    private fun passageBoundaries(text: String): IntArray {
        val blocked = BooleanArray(text.length + 1)
        fun protect(start: Int, end: Int) {
            if (end > start + 1) blocked.fill(true, start + 1, end)
        }

        // FOSS-Live handles both fence markers even inline. Match its stripping
        // behavior so the next frame can never expose a fenced block as new prose.
        var offset = 0
        while (true) {
            val marker = fencedMarker.find(text, offset) ?: break
            val closing = text.indexOf(marker.value, marker.range.last + 1)
            if (closing < 0) {
                protect(marker.range.first, text.length)
                break
            }
            offset = closing + marker.value.length
            protect(marker.range.first, offset)
        }

        val pending = ArrayDeque<Node>()
        pending.addLast(markdown.parse(text))
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            if (node is Code || node is FencedCodeBlock || node is IndentedCodeBlock ||
                node is Link || node is Image || node is HtmlBlock || node is HtmlInline
            ) {
                val spans = node.sourceSpans
                if (spans.isNotEmpty()) {
                    val end = spans.last().let { it.inputIndex + it.length }
                    protect(spans.first().inputIndex, end)
                }
            } else {
                var child = node.firstChild
                while (child != null) {
                    pending.addLast(child)
                    child = child.next
                }
            }
        }

        val boundaries = IntArray(text.length + 1)
        val sentences = BreakIterator.getSentenceInstance(Locale.ROOT).apply { setText(text) }
        var start = sentences.first()
        var end = sentences.next()
        while (end != BreakIterator.DONE) {
            if (end < text.length && !blocked[end]) {
                val sentence = text.substring(start, end).trimEnd()
                if (sentenceEnding.containsMatchIn(sentence) && !abbreviation.containsMatchIn(sentence)) {
                    boundaries[end] = SENTENCE
                }
            }
            start = end
            end = sentences.next()
        }
        for (gap in blankLine.findAll(text)) {
            val after = gap.range.last + 1
            if (after < text.length && !blocked[after] && gap.range.first != 0) {
                boundaries[after] = PARAGRAPH
            }
        }
        return boundaries
    }

    enum class Delivery { ACCEPTED, REJECTED, UNCONFIRMED, INTERRUPTED }
    data class Outcome(val delivery: Delivery, val accepted: Int, val total: Int)

    suspend fun submit(
        parts: List<String>, stillCurrent: suspend () -> Boolean,
        append: suspend (String) -> Delivery,
    ): Outcome {
        for ((index, part) in parts.withIndex()) {
            if (!stillCurrent()) return Outcome(Delivery.INTERRUPTED, index, parts.size)
            val outcome = append(part)
            if (outcome != Delivery.ACCEPTED) return Outcome(outcome, index, parts.size)
        }
        return Outcome(Delivery.ACCEPTED, parts.size, parts.size)
    }
}

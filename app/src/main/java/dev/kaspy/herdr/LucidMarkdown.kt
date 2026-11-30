package dev.kaspy.herdr

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.em
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Emphasis
import org.commonmark.node.Text as MarkdownText
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser
import java.net.URI

private const val MAX_MARKDOWN_CHARS = 48_000
private val lucidMarkdownParser = Parser.builder().extensions(listOf(TablesExtension.create())).build()
private val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace, background = PocketInk.copy(alpha = .13f))

internal fun renderLucidMarkdown(text: String): AnnotatedString {
    val source = lucidSafeDisplay(text, MAX_MARKDOWN_CHARS)
    return try {
        val doc = lucidMarkdownParser.parse(source)
        buildAnnotatedString { renderChildren(doc, 0, "\n\n") }
    } catch (_: MarkdownTooDeep) {
        // Keep unusually nested content visible and selectable instead of dropping it.
        AnnotatedString(source)
    }
}

private class MarkdownTooDeep : RuntimeException()
private fun displayLiteral(value: String) = lucidSafeDisplay(value, MAX_MARKDOWN_CHARS)

private fun AnnotatedString.Builder.renderChildren(parent: Node, depth: Int, separator: String = "") {
    var child = parent.firstChild
    while (child != null) {
        if (child !== parent.firstChild) append(separator)
        renderNode(child, depth + 1)
        child = child.next
    }
}

private fun AnnotatedString.Builder.renderNode(node: Node, depth: Int) {
    if (depth > 64) throw MarkdownTooDeep()
    when (node) {
        is MarkdownText -> append(displayLiteral(node.literal))
        is SoftLineBreak, is HardLineBreak -> append('\n')
        is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { renderChildren(node, depth) }
        is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { renderChildren(node, depth) }
        is Heading -> withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = (if (node.level == 1) 1.45 else if (node.level == 2) 1.25 else 1.12).em)) {
            renderChildren(node, depth)
        }
        is Code -> withStyle(codeStyle) { append(displayLiteral(node.literal)) }
        is FencedCodeBlock -> withStyle(codeStyle) { append(displayLiteral(node.literal.removeSuffix("\n"))) }
        is IndentedCodeBlock -> withStyle(codeStyle) { append(displayLiteral(node.literal.removeSuffix("\n"))) }
        is BlockQuote -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
            append("│ ")
            renderChildren(node, depth, "\n│ ")
        }
        is ListBlock -> {
            var number = if (node is OrderedList) node.markerStartNumber ?: 1 else null
            var item = node.firstChild
            while (item != null) {
                if (item !== node.firstChild) append('\n')
                append(number?.let { "$it. " } ?: "• ")
                renderNode(item, depth + 1)
                number = number?.plus(1)
                item = item.next
            }
        }
        is ListItem -> {
            var child = node.firstChild
            while (child != null) {
                if (child !== node.firstChild) append('\n')
                if (child is ListBlock) {
                    val list = child
                    val nested = buildAnnotatedString { renderNode(list, depth + 1) }
                    var start = 0
                    while (start < nested.length) {
                        append("    ")
                        val end = nested.text.indexOf('\n', start).let { if (it == -1) nested.length else it + 1 }
                        append(nested.subSequence(start, end))
                        start = end
                    }
                } else {
                    renderNode(child, depth + 1)
                }
                child = child.next
            }
        }
        is Link -> {
            val destination = safeLucidMarkdownUrl(node.destination)
            if (destination == null) renderChildren(node, depth)
            else withLink(LinkAnnotation.Url(destination, TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.Underline)))) {
                renderChildren(node, depth)
            }
        }
        // Remote Markdown never loads embedded images or HTML. Keep alt text and literal markup visible.
        is Image -> if (node.firstChild == null) append("[Image]") else renderChildren(node, depth)
        is HtmlBlock -> append(displayLiteral(node.literal.removeSuffix("\n")))
        is HtmlInline -> append(displayLiteral(node.literal))
        is ThematicBreak -> append("────────")
        is TableBlock, is TableBody -> renderChildren(node, depth, "\n")
        is TableRow -> renderChildren(node, depth, "  │  ")
        is TableCell -> if (node.isHeader) {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { renderChildren(node, depth) }
        } else renderChildren(node, depth)
        else -> renderChildren(node, depth)
    }
}

private fun safeLucidMarkdownUrl(value: String): String? {
    if (value != displayLiteral(value)) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    return value.takeIf {
        (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) &&
            uri.host != null && uri.rawUserInfo == null
    }
}

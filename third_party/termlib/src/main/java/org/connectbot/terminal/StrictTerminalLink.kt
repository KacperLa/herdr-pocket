/*
 * Herdr Pocket addition to the ConnectBot Termlib source overlay.
 * Licensed under the Apache License, Version 2.0.
 */
package org.connectbot.terminal

/** Visible cells of one physical terminal row. A hard newline is never joined. */
data class TerminalLinkRow(val text: String, val softWrapped: Boolean)

data class StrictTerminalLink(val url: String, val start: Int, val endExclusive: Int)

/**
 * Look up a plain HTTP(S) token at one actual cell. The only allowed cross-row
 * continuation is a native soft wrap; decoration/whitespace is real text.
 * Blank cells (NUL), oversized chains and unknown boundaries fail closed.
 */
fun strictTerminalLinkAt(
    row: Int,
    column: Int,
    lineCount: Int,
    lineAt: (Int) -> TerminalLinkRow,
): StrictTerminalLink? {
    if (row !in 0 until lineCount || column < 0) return null
    val selected = lineAt(row)
    if (column !in selected.text.indices || !selected.text[column].webTokenChar()) return null

    val (chain, tapOffset) = terminalRowChain(row, column, lineCount, lineAt) ?: return null

    var from = 0
    while (from < chain.length) {
        val opening = HTTP_SCHEME.find(chain, from) ?: return null
        val start = opening.range.first
        if (start > tapOffset) return null
        var end = opening.range.last + 1
        while (end < chain.length && chain[end].webTokenChar()) end++
        from = end
        // Never truncate an oversized/unsafe token into a different destination.
        if (tapOffset !in start until end || end - start > MAX_LINK_LENGTH) continue
        // A full physical row with no terminator can be a clipped/wrapped
        // server redraw whose cursor protocol did not preserve soft-wrap data.
        if (end == chain.length || !chain[end].webTokenTerminator()) return null
        val displayed = chain.substring(start, end).trimDetectedUrl()
        val last = start + displayed.length
        if (tapOffset < last && displayed.length > opening.value.length) {
            return StrictTerminalLink(displayed, start, last)
        }
    }
    return null
}

/**
 * Look up a plain file:// URI or file path token at one actual cell, using the
 * same native soft-wrap and boundary rules as [strictTerminalLinkAt].
 */
fun strictTerminalFileLinkAt(
    row: Int,
    column: Int,
    lineCount: Int,
    lineAt: (Int) -> TerminalLinkRow,
): StrictTerminalLink? {
    if (row !in 0 until lineCount || column < 0) return null
    val selected = lineAt(row)
    if (column !in selected.text.indices || !selected.text[column].fileTokenChar()) return null

    val (chain, tapOffset) = terminalRowChain(row, column, lineCount, lineAt) ?: return null
    var start = tapOffset
    while (start > 0 && chain[start - 1].fileTokenChar()) start--
    var end = tapOffset + 1
    while (end < chain.length && chain[end].fileTokenChar()) end++
    if (end - start > MAX_LINK_LENGTH) return null
    if (start > 0 && !chain[start - 1].fileTokenBoundary()) return null
    if (end == chain.length || !chain[end].fileTokenBoundary()) return null

    var trimEnd = end
    while (trimEnd > start && chain[trimEnd - 1] in ".:") trimEnd--
    if (tapOffset !in start until trimEnd) return null
    val candidate = chain.substring(start, trimEnd)
    if (!isTerminalFileLinkCandidate(candidate)) return null
    return StrictTerminalLink(candidate, start, trimEnd)
}

private fun terminalRowChain(
    row: Int,
    column: Int,
    lineCount: Int,
    lineAt: (Int) -> TerminalLinkRow,
): Pair<String, Int>? {
    val selected = lineAt(row)
    var first = row
    while (first > 0 && lineAt(first - 1).softWrapped) {
        if (row - first >= MAX_WRAP_ROWS - 1) return null
        first--
    }
    val chain = StringBuilder()
    var tapOffset = -1
    for (i in first until minOf(lineCount, first + MAX_WRAP_ROWS)) {
        val visible = if (i == row) selected else lineAt(i)
        if (chain.length + visible.text.length > MAX_SCAN_LENGTH) return null
        if (i == row) tapOffset = chain.length + column
        chain.append(visible.text)
        if (!visible.softWrapped) break
        // Do not expose a partial URL where the next soft-wrapped row is unavailable.
        if (i == lineCount - 1 || i == first + MAX_WRAP_ROWS - 1) return null
    }
    if (tapOffset < 0) return null
    return chain.toString() to tapOffset
}

private fun isTerminalFileLinkCandidate(token: String): Boolean {
    if (token.length < 2) return false
    if (token.startsWith("file://", ignoreCase = true)) return token.length > 7
    if ("://" in token) return false
    val locationMatch = FILE_LINE_SUFFIX.find(token)
    val hasLine = locationMatch != null
    val pathPart = if (locationMatch != null) token.substring(0, locationMatch.range.first) else token
    if (pathPart.isEmpty() || pathPart.startsWith("-") || pathPart.startsWith("//") ||
        pathPart.startsWith("~/") || "//" in pathPart || ':' in pathPart || '?' in pathPart ||
        '#' in pathPart || '%' in pathPart
    ) return false
    if (pathPart.startsWith("/")) {
        val trimmed = pathPart.trimEnd('/')
        if (trimmed.length < 2) return false
        val segs = trimmed.substring(1).split('/')
        return segs.all { it.isNotEmpty() && it != "." && it != ".." } && trimmed.any { it.isLetterOrDigit() }
    }
    if (pathPart.startsWith("./")) {
        val rest = pathPart.substring(2).trimEnd('/')
        if (rest.isEmpty()) return false
        val segs = rest.split('/')
        return segs.all { it.isNotEmpty() && it != "." && it != ".." } && rest.any { it.isLetterOrDigit() }
    }
    if ('/' in pathPart) {
        val trailingSlash = pathPart.endsWith("/")
        val clean = pathPart.trimEnd('/')
        val segs = clean.split('/')
        if (segs.any { it.isEmpty() || it == "." || it == ".." }) return false
        if (!clean.any { it.isLetter() }) return false
        return trailingSlash || segs.size >= 3 || hasLine || hasExtension(segs.last())
    }
    return hasLine && hasRecognizedExtension(pathPart)
}

private fun hasExtension(segment: String): Boolean {
    val dot = segment.lastIndexOf('.')
    if (dot <= 0 || dot == segment.lastIndex) return false
    val ext = segment.substring(dot + 1)
    return ext.length in 1..12 && ext.all { it.isLetterOrDigit() } && ext.any { it.isLetter() }
}

private fun hasRecognizedExtension(segment: String): Boolean {
    val dot = segment.lastIndexOf('.')
    if (dot <= 0 || dot == segment.lastIndex) return false
    return segment.substring(dot + 1).lowercase() in RECOGNIZED_FILE_EXTENSIONS
}

private val HTTP_SCHEME = Regex("(?<![\\p{L}\\p{N}\\p{M}\\p{Cf}_:/@.%=-])https?://", RegexOption.IGNORE_CASE)
private val FILE_LINE_SUFFIX = Regex("(?:(?:#L\\d+(?:-L?\\d+)?)|(?::\\d+(?::\\d+)?))$")
private val RECOGNIZED_FILE_EXTENSIONS = setOf(
    "kt", "kts", "java", "py", "pyi", "ts", "tsx", "js", "jsx", "mjs", "cjs",
    "rs", "go", "c", "cc", "cpp", "cxx", "h", "hh", "hpp", "rb", "swift", "zig",
    "md", "txt", "json", "jsonl", "yaml", "yml", "toml", "xml", "html", "css", "scss",
    "sh", "bash", "zsh", "fish", "sql", "gradle", "properties", "cfg", "conf", "ini",
    "env", "log", "csv", "diff", "patch", "lock", "proto", "graphql",
)
private const val MAX_LINK_LENGTH = 4096
private const val MAX_SCAN_LENGTH = 8192
private const val MAX_WRAP_ROWS = 24
private fun Char.webTokenChar() =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "/:@!$&'()*+,;=-._~%?#[]"

private fun Char.webTokenTerminator() =
    this == '\u0000' || isWhitespace() || this in "<>\"{}|`“”‘’"

private fun Char.fileTokenChar() =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "/._-+~@:#%"

private fun Char.fileTokenBoundary() =
    this == '\u0000' || isWhitespace() || this in "<>\"'{}[]()|`“”‘’,;!?="

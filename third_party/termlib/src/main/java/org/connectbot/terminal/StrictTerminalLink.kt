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
 * Look up a plain file:// URI or file path token at one actual cell.
 * Joins native soft-wrapped rows as well as TUI/multiplexer visually wrapped
 * rows (including indented or box-bordered continuations) when the wrap
 * boundary is unambiguous.
 */
fun strictTerminalFileLinkAt(
    row: Int,
    column: Int,
    lineCount: Int,
    lineAt: (Int) -> TerminalLinkRow,
): StrictTerminalLink? {
    if (row !in 0 until lineCount || column < 0) return null
    val rowCache = HashMap<Int, TerminalLinkRow>()
    fun getRow(index: Int): TerminalLinkRow = rowCache.getOrPut(index) { lineAt(index) }

    val selected = getRow(row)
    if (column !in selected.text.indices || !selected.text[column].fileTokenChar()) return null

    var curStart = column
    while (curStart > 0 && selected.text[curStart - 1].fileTokenChar()) curStart--
    var curEnd = column + 1
    while (curEnd < selected.text.length && selected.text[curEnd].fileTokenChar()) curEnd++

    val slices = ArrayDeque<FileTokenSlice>()
    slices.addLast(FileTokenSlice(row, curStart, curEnd))
    var totalLen = curEnd - curStart
    if (totalLen > MAX_LINK_LENGTH) return null

    while (slices.size < MAX_WRAP_ROWS) {
        val first = slices.first()
        if (first.row == 0) break
        val prevIndex = first.row - 1
        val prevRow = getRow(prevIndex)
        val firstRow = getRow(first.row)
        val prevSlice = if (prevRow.softWrapped) {
            if (first.start != 0) null
            else trailingFileToken(prevIndex, prevRow.text, prevRow.text.length, 0)
        } else {
            previousVisualWrapSlice(prevIndex, prevRow, firstRow, first)
        } ?: break
        totalLen += prevSlice.end - prevSlice.start
        if (totalLen > MAX_LINK_LENGTH) return null
        slices.addFirst(prevSlice)
    }

    run {
        val first = slices.first()
        if (first.row > 0 && first.start == 0) {
            val prevRow = getRow(first.row - 1)
            if (prevRow.softWrapped && prevRow.text.lastOrNull()?.fileTokenChar() == true) return null
        }
    }

    while (slices.size < MAX_WRAP_ROWS) {
        val last = slices.last()
        val lastRow = getRow(last.row)
        if (last.row == lineCount - 1) {
            if (lastRow.softWrapped && last.end == lastRow.text.length) return null
            break
        }
        val nextIndex = last.row + 1
        val nextRow = getRow(nextIndex)
        val nextSlice = if (lastRow.softWrapped) {
            if (last.end != lastRow.text.length) null
            else leadingFileToken(nextIndex, nextRow.text, 0)
        } else {
            nextVisualWrapSlice(lastRow, last, nextIndex, nextRow)
        } ?: break
        totalLen += nextSlice.end - nextSlice.start
        if (totalLen > MAX_LINK_LENGTH) return null
        slices.addLast(nextSlice)
    }

    val first = slices.first()
    val firstRow = getRow(first.row)
    if (first.start > 0 && !firstRow.text[first.start - 1].fileTokenBoundary()) return null

    val last = slices.last()
    val lastRow = getRow(last.row)
    if (last.end == lastRow.text.length) {
        if (lastRow.softWrapped) {
            if (last.row == lineCount - 1) return null
            val nextChar = getRow(last.row + 1).text.firstOrNull() ?: return null
            if (!nextChar.fileTokenBoundary()) return null
        } else if (last.row == lineCount - 1) {
            return null
        }
    } else if (!lastRow.text[last.end].fileTokenBoundary()) {
        return null
    }

    val joined = StringBuilder(totalLen)
    var tapOffset = -1
    for (slice in slices) {
        val text = getRow(slice.row).text
        if (slice.row == row) tapOffset = joined.length + (column - slice.start)
        joined.append(text, slice.start, slice.end)
    }
    if (tapOffset < 0) return null

    var trimEnd = joined.length
    while (trimEnd > 0 && joined[trimEnd - 1] in ".:") trimEnd--
    if (tapOffset !in 0 until trimEnd) return null
    val candidate = joined.substring(0, trimEnd)
    if (!isTerminalFileLinkCandidate(candidate)) return null
    return StrictTerminalLink(candidate, first.start, first.start + trimEnd)
}

private class FileTokenSlice(
    row: Int,
    start: Int,
    end: Int,
) {
    val row: Int = row
    val start: Int = start
    val end: Int = end
}

private fun leadingFileToken(row: Int, text: String, start: Int): FileTokenSlice? {
    if (start !in text.indices || !text[start].fileTokenChar()) return null
    var end = start + 1
    while (end < text.length && text[end].fileTokenChar()) end++
    return FileTokenSlice(row, start, end)
}

private fun trailingFileToken(row: Int, text: String, end: Int, minStart: Int): FileTokenSlice? {
    if (end <= minStart || end > text.length || !text[end - 1].fileTokenChar()) return null
    var start = end - 1
    while (start > minStart && text[start - 1].fileTokenChar()) start--
    return FileTokenSlice(row, start, end)
}

private fun previousVisualWrapSlice(
    prevIndex: Int,
    prevRow: TerminalLinkRow,
    nextRow: TerminalLinkRow,
    nextSlice: FileTokenSlice,
): FileTokenSlice? {
    if (prevRow.softWrapped) return null
    val nextLeftBorder = leadingPaneBorder(nextRow.text, nextSlice.start) ?: return null
    if (nextLeftBorder >= 0 &&
        (nextLeftBorder >= prevRow.text.length || prevRow.text[nextLeftBorder] != nextRow.text[nextLeftBorder])
    ) return null
    val nextRightBorder = enclosingRightBorder(nextRow.text, nextSlice.end)
    val paneLimit = if (nextRightBorder >= 0) {
        if (nextRightBorder >= prevRow.text.length || prevRow.text[nextRightBorder] != nextRow.text[nextRightBorder]) {
            return null
        }
        nextRightBorder
    } else {
        prevRow.text.length
    }
    var prevEnd = paneLimit
    while (prevEnd > nextLeftBorder + 1 && prevRow.text[prevEnd - 1].isBlankCell()) prevEnd--
    val prevSlice = trailingFileToken(prevIndex, prevRow.text, prevEnd, nextLeftBorder + 1) ?: return null
    return prevSlice.takeIf { canVisuallyWrap(prevRow.text, prevSlice, nextRow.text, nextSlice) }
}

private fun nextVisualWrapSlice(
    prevRow: TerminalLinkRow,
    prevSlice: FileTokenSlice,
    nextIndex: Int,
    nextRow: TerminalLinkRow,
): FileTokenSlice? {
    if (prevRow.softWrapped) return null
    val prevRightEdge = trailingPaneRightEdge(prevRow.text, prevSlice.end) ?: return null
    val prevLeftBorder = enclosingLeftBorder(prevRow.text, prevSlice.start)
    if (prevLeftBorder >= 0 &&
        (prevLeftBorder >= nextRow.text.length || nextRow.text[prevLeftBorder] != prevRow.text[prevLeftBorder])
    ) return null
    val paneLimit = if (prevRightEdge < prevRow.text.length) {
        if (prevRightEdge >= nextRow.text.length || nextRow.text[prevRightEdge] != prevRow.text[prevRightEdge]) {
            return null
        }
        prevRightEdge
    } else {
        nextRow.text.length
    }
    var nextStart = prevLeftBorder + 1
    while (nextStart < paneLimit && nextRow.text[nextStart].isBlankCell()) nextStart++
    if (nextStart >= paneLimit) return null
    val nextSlice = leadingFileToken(nextIndex, nextRow.text, nextStart) ?: return null
    return nextSlice.takeIf { canVisuallyWrap(prevRow.text, prevSlice, nextRow.text, nextSlice) }
}

private fun canVisuallyWrap(
    prevText: String,
    prevSlice: FileTokenSlice,
    nextText: String,
    nextSlice: FileTokenSlice,
): Boolean {
    val prevLeftBorder = enclosingLeftBorder(prevText, prevSlice.start)
    val nextLeftBorder = leadingPaneBorder(nextText, nextSlice.start) ?: return false
    if (prevLeftBorder != nextLeftBorder) return false
    if (prevLeftBorder >= 0 && prevText[prevLeftBorder] != nextText[nextLeftBorder]) return false

    val prevRightEdge = trailingPaneRightEdge(prevText, prevSlice.end) ?: return false
    val nextRightBorder = enclosingRightBorder(nextText, nextSlice.end)
    val prevRightBorder = if (prevRightEdge < prevText.length) prevRightEdge else -1
    if (prevRightBorder != nextRightBorder) return false
    if (prevRightBorder >= 0 && prevText[prevRightBorder] != nextText[nextRightBorder]) return false

    val paneStart = prevLeftBorder + 1
    val paneWidth = prevRightEdge - paneStart
    if (paneWidth <= 0) return false

    var prevContentStart = paneStart
    while (prevContentStart < prevSlice.start && prevText[prevContentStart].isBlankCell()) prevContentStart++
    val maxIndent = maxOf(prevSlice.start, prevContentStart + 4)
    if (nextSlice.start > maxIndent) return false

    val prevToken = prevText.substring(prevSlice.start, prevSlice.end)
    val nextToken = nextText.substring(nextSlice.start, nextSlice.end)
    if (prevToken.isEmpty() || nextToken.isEmpty()) return false

    val trailingGap = prevRightEdge - prevSlice.end
    val usedWidth = prevSlice.end - paneStart
    val prevLastSegment = prevToken.substringAfterLast('/')
    val prevHasLineSuffix = FILE_LINE_SUFFIX.containsMatchIn(prevToken)
    val prevHasRecognizedExt = !prevHasLineSuffix && hasRecognizedExtension(prevLastSegment)
    val prevHasAnyExt = !prevHasLineSuffix && hasExtension(prevLastSegment)
    val prevCompleteEnd = prevHasLineSuffix || prevHasRecognizedExt || prevHasAnyExt
    val fitsWrapGeometry = when {
        trailingGap <= 2 -> true
        trailingGap <= 4 && (('/' in prevToken && !prevCompleteEnd) || prevToken.endsWith('/') ||
            nextToken.startsWith(':') || nextToken.startsWith("#L")) -> true
        prevToken.endsWith('/') && prevToken.indexOf('/') < prevToken.lastIndex &&
            usedWidth >= paneWidth / 2 && trailingGap < nextToken.length + 1 -> true
        prevToken.endsWith('-') && '/' in prevToken &&
            usedWidth >= paneWidth / 2 && trailingGap < nextToken.length + 1 -> true
        else -> false
    }
    if (!fitsWrapGeometry) return false

    if (nextToken.startsWith("./") || nextToken.startsWith("file://", ignoreCase = true) || "://" in nextToken) {
        return false
    }
    if ("://" in prevToken && !prevToken.startsWith("file://", ignoreCase = true)) return false

    if (prevToken.endsWith(':')) {
        val fileSchemeBreak = prevToken.equals("file:", ignoreCase = true) && nextToken.startsWith("//")
        val lineNumberBreak = ('/' in prevToken || hasRecognizedExtension(prevToken.dropLast(1))) &&
            nextToken[0].isDigit()
        if (!fileSchemeBreak && !lineNumberBreak) return false
    }
    if (prevToken.endsWith('.') && prevToken != ".") {
        if (prevTokenHasCompleteEnd(prevToken.dropLast(1))) return false
        val nextPathPart = stripFileLineSuffix(nextToken)
        if ('/' in nextToken || nextPathPart.isEmpty() || !hasRecognizedExtension("a.$nextPathPart")) return false
    }
    if (nextToken.startsWith('/')) {
        val prevIsPrefix = '/' in prevToken || prevToken == "." || prevToken.equals("file:", ignoreCase = true)
        if (!prevIsPrefix || prevCompleteEnd || trailingGap > 2) return false
    }
    if (prevToken.all { it.isLetter() } && isTerminalFileLinkCandidate(nextToken)) {
        return false
    }
    if (prevHasLineSuffix) {
        val isLineContinuation = trailingGap == 0 && (
            (nextToken.startsWith(':') && nextToken.length > 1 && nextToken.substring(1).all { it.isDigit() }) ||
                (nextToken.startsWith('-') && FILE_LINE_SUFFIX.matches("#L1$nextToken"))
            )
        if (!isLineContinuation) return false
    } else if (prevHasRecognizedExt || prevHasAnyExt) {
        val isLineSuffix = nextToken.startsWith(':') || nextToken.startsWith("#L")
        val nextPathPart = stripFileLineSuffix(nextToken)
        val completesRecognizedExt = trailingGap == 0 && '/' !in nextToken &&
            nextPathPart.isNotEmpty() && nextPathPart.all { it.isLowerCase() || it.isDigit() } &&
            hasRecognizedExtension(prevLastSegment + nextPathPart)
        if (!isLineSuffix && !completesRecognizedExt) return false
    } else if (isTerminalFileLinkCandidate(prevToken) && !prevToken.endsWith('/') && !prevToken.endsWith('-') &&
        '/' !in nextToken && '.' !in nextToken && ':' !in nextToken && '#' !in nextToken &&
        nextToken[0].isUpperCase()
    ) {
        val nextRightEdge = trailingPaneRightEdge(nextText, nextSlice.end)
        if (nextRightEdge == null || nextRightEdge - nextSlice.end > 2) return false
    }
    return true
}

private fun stripFileLineSuffix(token: String): String {
    val match = FILE_LINE_SUFFIX.find(token) ?: return token
    return token.substring(0, match.range.first)
}

private fun prevTokenHasCompleteEnd(token: String): Boolean {
    if (FILE_LINE_SUFFIX.containsMatchIn(token)) return true
    val lastSegment = token.substringAfterLast('/')
    return hasRecognizedExtension(lastSegment) || hasExtension(lastSegment)
}

private fun leadingPaneBorder(text: String, tokenStart: Int): Int? {
    var i = tokenStart - 1
    while (i >= 0 && text[i].isBlankCell()) i--
    return when {
        i < 0 -> -1
        text[i].isVerticalBoxBorder() -> i
        else -> null
    }
}

private fun enclosingLeftBorder(text: String, col: Int): Int {
    var i = col - 1
    while (i >= 0) {
        if (text[i].isVerticalBoxBorder()) return i
        i--
    }
    return -1
}

private fun trailingPaneRightEdge(text: String, tokenEnd: Int): Int? {
    var i = tokenEnd
    while (i < text.length && text[i].isBlankCell()) i++
    return when {
        i == text.length -> text.length
        text[i].isVerticalBoxBorder() -> i
        else -> null
    }
}

private fun enclosingRightBorder(text: String, col: Int): Int {
    var i = col
    while (i < text.length) {
        if (text[i].isVerticalBoxBorder()) return i
        i++
    }
    return -1
}

private fun Char.isBlankCell() = this == ' ' || this == '\u0000'

private fun Char.isVerticalBoxBorder() = this in "│┃║┆┇┊┋"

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
    this == '\u0000' || isWhitespace() || this in "<>\"'{}[]()|`“”‘’,;!?=*" || this in '\u2500'..'\u257F'

package dev.kaspy.herdr

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.Locale

internal data class TerminalFileLink(
    val path: String,
    val absolute: Boolean,
    val line: Int? = null,
) {
    val displayLabel: String
        get() = if (line != null) "$path:$line" else path

    companion object {
        private const val MAX_LINE = 1_000_000
        private val ENCODED_BYTE = Regex("%([A-Fa-f0-9]{2})")
        private val FRAGMENT_LINE = Regex("^L?(\\d+)(?:-L?\\d+)?$")
        private val SUFFIX_HASH_LINE = Regex("#L(\\d+)(?:-L?\\d+)?$")
        private val SUFFIX_COLON_LINE = Regex(":(\\d+)(?::\\d+)?$")

        /**
         * Parses a terminal file link. For OSC 8 hyperlinks ([osc8] = true), only explicit
         * `file://` URIs are accepted; for plain-text terminal hits, both `file://` URIs
         * and relative/absolute POSIX file paths (with optional `:line`, `:line:col`, or `#Lline`)
         * are accepted.
         */
        fun parse(raw: String, osc8: Boolean = false): TerminalFileLink? {
            if (raw.length !in 2..4096) return null
            if (raw.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) return null
            if (raw.startsWith("file://", ignoreCase = true)) return parseFileUri(raw)
            if (osc8 || "://" in raw) return null

            val (withoutLine, line) = stripLineSuffix(raw)
            if (withoutLine.isEmpty() || withoutLine.startsWith("~/") || '\\' in withoutLine) return null
            if (withoutLine.startsWith("/")) {
                val abs = AgentFiles.absolute(withoutLine) ?: return null
                if (abs == "/") return null
                return TerminalFileLink(path = abs, absolute = true, line = line)
            }

            var rel = withoutLine
            while (rel.startsWith("./")) rel = rel.substring(2)
            rel = rel.trimEnd('/')
            if (rel.isEmpty() || rel.startsWith("/") || "//" in rel) return null
            val parts = rel.split('/')
            if (parts.size > 64 || !parts.all(AgentFiles::entryName)) return null
            return TerminalFileLink(path = parts.joinToString("/"), absolute = false, line = line)
        }

        private fun parseFileUri(raw: String): TerminalFileLink? {
            if (raw.any { it !in '!'..'~' || it == '\\' }) return null
            if (ENCODED_BYTE.findAll(raw).any {
                    val byte = it.groupValues[1].toInt(16)
                    byte < 32 || byte == 127
                }
            ) return null
            val uri = try { URI(raw) } catch (_: URISyntaxException) { return null }
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "file" || uri.isOpaque || uri.rawUserInfo != null || uri.rawQuery != null || uri.port != -1) {
                return null
            }
            val rawPath = uri.rawPath ?: return null
            if (rawPath.isEmpty() || !rawPath.startsWith("/")) return null
            // Decode %XX sequences strictly as UTF-8 without turning '+' into space.
            val decoded = runCatching {
                URLDecoder.decode(rawPath.replace("+", "%2B"), Charsets.UTF_8.name())
            }.getOrNull() ?: return null
            val fragmentLine = uri.fragment?.let { frag ->
                FRAGMENT_LINE.matchEntire(frag)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..MAX_LINE }
            }
            val (pathWithoutLine, pathLine) = stripLineSuffix(decoded)
            val abs = AgentFiles.absolute(pathWithoutLine) ?: return null
            if (abs == "/") return null
            return TerminalFileLink(path = abs, absolute = true, line = fragmentLine ?: pathLine)
        }

        private fun stripLineSuffix(value: String): Pair<String, Int?> {
            SUFFIX_HASH_LINE.find(value)?.let { match ->
                val line = match.groupValues[1].toIntOrNull()?.takeIf { it in 1..MAX_LINE }
                return value.substring(0, match.range.first) to line
            }
            SUFFIX_COLON_LINE.find(value)?.let { match ->
                val line = match.groupValues[1].toIntOrNull()?.takeIf { it in 1..MAX_LINE }
                return value.substring(0, match.range.first) to line
            }
            return value to null
        }

        /**
         * Resolves [link] relative to the terminal's working folder [agentRoot].
         * Paths inside [agentRoot] keep [agentRoot] as the File Explorer root so Back
         * walks up through parent folders to the agent's directory; absolute paths outside
         * [agentRoot] anchor at their parent directory.
         */
        fun resolveInRoot(agentRoot: String, link: TerminalFileLink): ResolvedTerminalFileTarget? {
            val safeRoot = AgentFiles.absolute(agentRoot) ?: return null
            if (!link.absolute) {
                val parts = link.path.split('/').filter { it.isNotEmpty() }
                if (parts.isEmpty() || parts.size > 64 || !parts.all(AgentFiles::entryName)) return null
                return ResolvedTerminalFileTarget(root = safeRoot, parts = parts, line = link.line)
            }
            val target = AgentFiles.absolute(link.path) ?: return null
            if (AgentFiles.contains(safeRoot, target)) {
                val rel = when {
                    target == safeRoot -> ""
                    safeRoot == "/" -> target.removePrefix("/")
                    else -> target.removePrefix("$safeRoot/")
                }
                val parts = rel.split('/').filter { it.isNotEmpty() }
                if (parts.size > 64 || !parts.all(AgentFiles::entryName)) return null
                return ResolvedTerminalFileTarget(root = safeRoot, parts = parts, line = link.line)
            }
            if (target == "/") return ResolvedTerminalFileTarget(root = "/", parts = emptyList(), line = link.line)
            val parent = target.substringBeforeLast('/').ifEmpty { "/" }
            val name = target.substringAfterLast('/')
            if (AgentFiles.absolute(parent) != parent || !AgentFiles.entryName(name)) return null
            return ResolvedTerminalFileTarget(root = parent, parts = listOf(name), line = link.line)
        }
    }
}

internal data class ResolvedTerminalFileTarget(
    val root: String,
    val parts: List<String>,
    val line: Int?,
)

package dev.kaspy.herdr

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal enum class GitDiffMode { ALL, UNSTAGED, STAGED }

internal enum class GitDiffFileStatus { MODIFIED, ADDED, DELETED, RENAMED, COPIED }

internal enum class GitDiffLineKind { CONTEXT, ADD, DELETE, META }

internal data class GitDiffLine(
    val kind: GitDiffLineKind,
    val oldLine: Int?,
    val newLine: Int?,
    val text: String,
)

internal data class GitDiffHunk(
    val header: String,
    val oldStart: Int,
    val newStart: Int,
    val lines: List<GitDiffLine>,
)

internal data class GitDiffFile(
    val oldPath: String?,
    val newPath: String?,
    val displayPath: String,
    val status: GitDiffFileStatus,
    val additions: Int,
    val deletions: Int,
    val binary: Boolean,
    val hunks: List<GitDiffHunk>,
)

internal data class GitDiffSummary(
    val branch: String,
    val repoRoot: String,
    val relativeDir: String,
    val hasHead: Boolean,
    val mode: GitDiffMode,
    val files: List<GitDiffFile>,
    val untracked: List<String>,
    val untrackedTruncated: Boolean,
    val truncated: Boolean,
) {
    val totalAdditions: Int get() = files.sumOf { it.additions }
    val totalDeletions: Int get() = files.sumOf { it.deletions }
}

internal sealed interface GitDiffResponse {
    data class Ready(val summary: GitDiffSummary) : GitDiffResponse
    data object NotARepo : GitDiffResponse
    data class Failure(val message: String, val canRetry: Boolean = true) : GitDiffResponse
}

internal object AgentGitDiff {
    const val MAX_DIFF_BYTES = 512 * 1024
    const val MAX_UNTRACKED = 200
    const val EXIT_NOT_A_REPO = 10
    const val EXIT_DIR_MISSING = 11
    const val EXIT_GIT_NOT_FOUND = 127

    private const val HEADER = "HERDR_GIT_DIFF_V1"
    private const val RECORD_SEP: Byte = 0x1E
    private val UNTRACKED_MARKER = byteArrayOf(RECORD_SEP) + "UNTRACKED\n".toByteArray(Charsets.UTF_8)
    private val DIFF_MARKER = byteArrayOf(RECORD_SEP) + "DIFF\n".toByteArray(Charsets.UTF_8)
    private val hunkHeaderPattern = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@(.*)$""")

    internal val GitCli = RemoteCli(
        variable = "git_bin",
        program = "git",
        homeCandidates = listOf(".local/bin/git"),
        absoluteCandidates = listOf("/usr/bin/git", "/usr/local/bin/git", "/opt/homebrew/bin/git"),
        notFound = "git is not installed on this host.",
    )

    /** Builds a read-only POSIX shell command that inspects Git diff scoped to [folder]. */
    fun command(folder: String, mode: GitDiffMode): RemoteCommand? {
        val dir = AgentFiles.absolute(folder) ?: return null
        val quotedDir = ShellCommand.quote(dir)
        val git = "\"\$git_bin\" -C \"\$dir\""
        val diffBase = "$git --no-pager -c color.ui=false -c core.quotepath=false " +
            "-c diff.mnemonicPrefix=false -c diff.noprefix=false diff --no-ext-diff --no-textconv"
        val diffCap = MAX_DIFF_BYTES + 1
        val untrackedCap = MAX_UNTRACKED + 1
        val untrackedStep = if (mode == GitDiffMode.STAGED) "" else
            "run_capped -n $untrackedCap $git -c core.quotepath=false ls-files --others --exclude-standard -- . || exit \$?\n"
        val diffStep = when (mode) {
            GitDiffMode.ALL -> buildString {
                append("if [ \"\$has_head\" = \"1\" ]; then\n")
                append("    run_capped -c ").append(diffCap).append(' ').append(diffBase).append(" HEAD -- . || exit \$?\n")
                append("else\n")
                append("    empty_tree=\$($git hash-object -t tree /dev/null) || exit \$?\n")
                append("    run_capped -c ").append(diffCap).append(' ').append(diffBase).append(" \"\$empty_tree\" -- . || exit \$?\n")
                append("fi")
            }
            GitDiffMode.UNSTAGED -> "run_capped -c $diffCap $diffBase -- . || exit \$?"
            GitDiffMode.STAGED -> "run_capped -c $diffCap $diffBase --cached -- . || exit \$?"
        }
        val body = buildString {
            append("dir=").append(quotedDir).append('\n')
            append("[ -d \"\$dir\" ] || exit ").append(EXIT_DIR_MISSING).append('\n')
            append("inside=\$($git rev-parse --is-inside-work-tree 2>/dev/null) || exit ")
                .append(EXIT_NOT_A_REPO).append('\n')
            append("[ \"\$inside\" = \"true\" ] || exit ").append(EXIT_NOT_A_REPO).append('\n')
            append("top=\$($git rev-parse --show-toplevel 2>/dev/null) || exit ")
                .append(EXIT_NOT_A_REPO).append('\n')
            append("prefix=\$($git rev-parse --show-prefix 2>/dev/null || printf '')\n")
            append("if $git rev-parse --verify --quiet HEAD >/dev/null 2>&1; then\n")
            append("    has_head=1\n")
            append("    branch=\$($git symbolic-ref --quiet --short HEAD 2>/dev/null || ")
            append("$git rev-parse --short HEAD 2>/dev/null || printf 'HEAD')\n")
            append("else\n")
            append("    has_head=0\n")
            append("    branch=\$($git symbolic-ref --quiet --short HEAD 2>/dev/null || printf '(no commits)')\n")
            append("fi\n")
            append("exec 4>&1\n")
            append("run_capped() {\n")
            append("    cap_flag=\$1\n")
            append("    cap_val=\$2\n")
            append("    shift 2\n")
            append("    rc=\$({\n")
            append("        {\n")
            append("            \"\$@\"\n")
            append("            printf '%s\\n' \"\$?\" >&3\n")
            append("        } 4>&- | head \"\$cap_flag\" \"\$cap_val\" >&4 3>&-\n")
            append("    } 3>&1) || return \$?\n")
            append("    case \"\$rc\" in\n")
            append("        0|141) return 0 ;;\n")
            append("        [0-9]*) return \"\$rc\" ;;\n")
            append("        *) return 1 ;;\n")
            append("    esac\n")
            append("}\n")
            append("printf '%s\\n' '").append(HEADER).append("'\n")
            append("printf 'BRANCH:%s\\n' \"\$branch\"\n")
            append("printf 'TOP:%s\\n' \"\$top\"\n")
            append("printf 'PREFIX:%s\\n' \"\$prefix\"\n")
            append("printf 'HAS_HEAD:%s\\n' \"\$has_head\"\n")
            append("printf '\\036UNTRACKED\\n'\n")
            append(untrackedStep)
            append("printf '\\036DIFF\\n'\n")
            append(diffStep)
        }
        return ShellCommand.script(GitCli, body)
    }

    fun parseResponse(stdout: ByteArray, exitStatus: Int?, mode: GitDiffMode): GitDiffResponse {
        when (exitStatus) {
            EXIT_NOT_A_REPO -> return GitDiffResponse.NotARepo
            EXIT_DIR_MISSING -> return GitDiffResponse.Failure("This folder is no longer available.", canRetry = false)
            EXIT_GIT_NOT_FOUND -> return GitDiffResponse.Failure("Git is not installed on this host.", canRetry = false)
            0 -> Unit
            else -> return GitDiffResponse.Failure("Could not load Git diff. Try again.")
        }
        val untrackedAt = indexOfBytes(stdout, UNTRACKED_MARKER, 0)
            ?: return GitDiffResponse.Failure("Could not read Git diff output. Try again.")
        val diffAt = indexOfBytes(stdout, DIFF_MARKER, untrackedAt + UNTRACKED_MARKER.size)
            ?: return GitDiffResponse.Failure("Could not read Git diff output. Try again.")

        val metaText = decodeLenientUtf8(stdout, 0, untrackedAt)
        val metaLines = metaText.split('\n').map { it.removeSuffix("\r") }
        if (metaLines.firstOrNull() != HEADER) {
            return GitDiffResponse.Failure("Could not read Git diff output. Try again.")
        }
        var branch = ""
        var top = ""
        var prefix = ""
        var hasHead = true
        for (line in metaLines.drop(1)) {
            when {
                line.startsWith("BRANCH:") -> branch = sanitizeMeta(line.substring(7))
                line.startsWith("TOP:") -> top = sanitizeMeta(line.substring(4))
                line.startsWith("PREFIX:") -> prefix = sanitizeMeta(line.substring(7)).trimEnd('/')
                line.startsWith("HAS_HEAD:") -> hasHead = line.substring(9).trim() == "1"
            }
        }
        if (top.isEmpty()) return GitDiffResponse.Failure("Could not read Git repository details. Try again.")

        val untrackedStart = untrackedAt + UNTRACKED_MARKER.size
        val untrackedRaw = if (diffAt > untrackedStart) {
            decodeLenientUtf8(stdout, untrackedStart, diffAt - untrackedStart)
                .split('\n')
                .map { sanitizeMeta(it.removeSuffix("\r")) }
                .filter { it.isNotEmpty() }
        } else emptyList()
        val untrackedTruncated = untrackedRaw.size > MAX_UNTRACKED
        val untracked = if (untrackedTruncated) untrackedRaw.take(MAX_UNTRACKED) else untrackedRaw

        val diffStart = diffAt + DIFF_MARKER.size
        val diffLen = stdout.size - diffStart
        val truncated = diffLen > MAX_DIFF_BYTES
        val boundedLen = minOf(diffLen, MAX_DIFF_BYTES)
        var diffText = if (boundedLen > 0) decodeLenientUtf8(stdout, diffStart, boundedLen) else ""
        if (truncated) {
            val lastNewline = diffText.lastIndexOf('\n')
            if (lastNewline >= 0) diffText = diffText.substring(0, lastNewline)
        }
        val files = parseUnifiedDiff(diffText)
        return GitDiffResponse.Ready(
            GitDiffSummary(
                branch = branch.ifBlank { "HEAD" },
                repoRoot = top,
                relativeDir = prefix,
                hasHead = hasHead,
                mode = mode,
                files = files,
                untracked = untracked,
                untrackedTruncated = untrackedTruncated,
                truncated = truncated,
            )
        )
    }

    internal fun parseUnifiedDiff(text: String): List<GitDiffFile> {
        if (text.isBlank()) return emptyList()
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val sections = ArrayList<List<String>>()
        var current: ArrayList<String>? = null
        for (line in lines) {
            if (line.startsWith("diff --git ")) {
                current?.let { sections.add(it) }
                current = ArrayList<String>().apply { add(line) }
            } else {
                current?.add(line)
            }
        }
        current?.let { sections.add(it) }
        return sections.mapNotNull(::parseFileSection)
    }

    private fun parseFileSection(section: List<String>): GitDiffFile? {
        val first = section.firstOrNull() ?: return null
        val (headerOld, headerNew) = parseDiffGitHeader(first)
        var oldPath: String? = headerOld
        var newPath: String? = headerNew
        var isNew = false
        var isDeleted = false
        var isRenamed = false
        var isCopied = false
        var binary = false
        val hunks = ArrayList<GitDiffHunk>()
        var additions = 0
        var deletions = 0

        var index = 1
        while (index < section.size) {
            val line = section[index]
            if (line.startsWith("@@ ")) break
            when {
                line.startsWith("new file mode ") -> isNew = true
                line.startsWith("deleted file mode ") -> isDeleted = true
                line.startsWith("rename from ") -> {
                    isRenamed = true
                    oldPath = unquoteGitPath(line.substring("rename from ".length))
                }
                line.startsWith("rename to ") -> {
                    isRenamed = true
                    newPath = unquoteGitPath(line.substring("rename to ".length))
                }
                line.startsWith("copy from ") -> {
                    isCopied = true
                    oldPath = unquoteGitPath(line.substring("copy from ".length))
                }
                line.startsWith("copy to ") -> {
                    isCopied = true
                    newPath = unquoteGitPath(line.substring("copy to ".length))
                }
                line.startsWith("--- ") -> {
                    val raw = line.substring(4).removeSuffix("\t")
                    if (raw == "/dev/null") {
                        isNew = true
                        oldPath = null
                    } else {
                        oldPath = stripDiffPrefix(unquoteGitPath(raw), "a/")
                    }
                }
                line.startsWith("+++ ") -> {
                    val raw = line.substring(4).removeSuffix("\t")
                    if (raw == "/dev/null") {
                        isDeleted = true
                        newPath = null
                    } else {
                        newPath = stripDiffPrefix(unquoteGitPath(raw), "b/")
                    }
                }
                (line.startsWith("Binary files ") && line.endsWith(" differ")) || line == "GIT binary patch" -> {
                    binary = true
                }
            }
            index++
        }

        // Trim trailing empty split artifact at EOF when the raw diff ends with '\n'.
        var end = section.size
        while (end > index && section[end - 1].isEmpty()) end--

        while (index < end) {
            val line = section[index]
            val match = hunkHeaderPattern.matchEntire(line)
            if (match == null) {
                index++
                continue
            }
            val oldStart = match.groupValues[1].toIntOrNull() ?: 1
            val newStart = match.groupValues[3].toIntOrNull() ?: 1
            var oldCur = oldStart
            var newCur = newStart
            val hunkLines = ArrayList<GitDiffLine>()
            index++
            while (index < end && !section[index].startsWith("@@ ")) {
                val raw = section[index]
                when {
                    raw.startsWith("+") -> {
                        hunkLines.add(GitDiffLine(GitDiffLineKind.ADD, null, newCur++, sanitizeDiffText(raw.substring(1))))
                        additions++
                    }
                    raw.startsWith("-") -> {
                        hunkLines.add(GitDiffLine(GitDiffLineKind.DELETE, oldCur++, null, sanitizeDiffText(raw.substring(1))))
                        deletions++
                    }
                    raw.startsWith(" ") -> {
                        hunkLines.add(GitDiffLine(GitDiffLineKind.CONTEXT, oldCur++, newCur++, sanitizeDiffText(raw.substring(1))))
                    }
                    raw.startsWith("\\") -> {
                        hunkLines.add(GitDiffLine(GitDiffLineKind.META, null, null, sanitizeDiffText(raw)))
                    }
                    raw.isEmpty() -> {
                        hunkLines.add(GitDiffLine(GitDiffLineKind.CONTEXT, oldCur++, newCur++, ""))
                    }
                }
                index++
            }
            hunks.add(GitDiffHunk(sanitizeDiffText(line), oldStart, newStart, hunkLines))
        }

        val status = when {
            isRenamed -> GitDiffFileStatus.RENAMED
            isCopied -> GitDiffFileStatus.COPIED
            isNew -> GitDiffFileStatus.ADDED
            isDeleted -> GitDiffFileStatus.DELETED
            else -> GitDiffFileStatus.MODIFIED
        }
        val safeOld = oldPath?.let(::sanitizeMeta)?.takeIf { it.isNotEmpty() }
        val safeNew = newPath?.let(::sanitizeMeta)?.takeIf { it.isNotEmpty() }
        val displayPath = when {
            (isRenamed || isCopied) && safeOld != null && safeNew != null && safeOld != safeNew -> "$safeOld → $safeNew"
            else -> safeNew ?: safeOld ?: return null
        }
        return GitDiffFile(
            oldPath = safeOld,
            newPath = safeNew,
            displayPath = displayPath,
            status = status,
            additions = additions,
            deletions = deletions,
            binary = binary,
            hunks = hunks,
        )
    }

    private fun parseDiffGitHeader(line: String): Pair<String?, String?> {
        val rest = line.removePrefix("diff --git ").trim()
        if (rest.isEmpty()) return null to null
        // When both sides have identical paths (the common case), matching the split handles spaces cleanly.
        var search = 0
        var fallback: Pair<String?, String?>? = null
        while (true) {
            val split = rest.indexOf(" b/", search)
            if (split < 0) break
            val leftRaw = rest.substring(0, split)
            val rightRaw = rest.substring(split + 1)
            val left = stripDiffPrefix(unquoteGitPath(leftRaw), "a/")
            val right = stripDiffPrefix(unquoteGitPath(rightRaw), "b/")
            if (fallback == null) fallback = left to right
            if (left == right) return left to right
            search = split + 3
        }
        return fallback ?: (null to null)
    }

    private fun stripDiffPrefix(path: String, prefix: String): String =
        if (path.startsWith(prefix)) path.substring(prefix.length) else path

    private fun unquoteGitPath(raw: String): String {
        if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
            return raw.substring(1, raw.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        return raw
    }

    private fun decodeLenientUtf8(bytes: ByteArray, offset: Int, length: Int): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int? {
        if (needle.isEmpty() || from < 0 || haystack.size - from < needle.size) return null
        outer@ for (i in from..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return null
    }

    private fun sanitizeMeta(value: String): String = buildString(value.length) {
        for (ch in value) {
            if (!ch.isISOControl() && Character.getType(ch) != Character.FORMAT.toInt()) append(ch)
        }
    }

    private fun sanitizeDiffText(value: String): String = buildString(value.length) {
        for (ch in value) {
            if (ch == '\t' || (!ch.isISOControl() && Character.getType(ch) != Character.FORMAT.toInt())) append(ch)
        }
    }
}

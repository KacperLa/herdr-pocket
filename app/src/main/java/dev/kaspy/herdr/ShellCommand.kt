package dev.kaspy.herdr

/**
 * Describes one remote CLI that the app resolves on an SSH host.
 *
 * [variable] receives the resolved executable path. Candidates are tried in
 * declaration order: PATH first, then HOME-relative paths, then absolute paths.
 * [notFound] is printed verbatim on stderr when nothing matches.
 */
internal class RemoteCli(
    val variable: String,
    val program: String,
    val homeCandidates: List<String>,
    val absoluteCandidates: List<String>,
    val notFound: String,
) {
    val resolver: String = buildString {
        append("if command -v ").append(program).append(" >/dev/null 2>&1; then\n")
        append("    ").append(variable).append('=').append(program).append('\n')
        for (candidate in homeCandidates) {
            append("elif [ -n \"\${HOME:-}\" ] && [ -x \"\$HOME/").append(candidate).append("\" ]; then\n")
            append("    ").append(variable).append("=\"\$HOME/").append(candidate).append("\"\n")
        }
        for (candidate in absoluteCandidates) {
            append("elif [ -x ").append(candidate).append(" ]; then\n")
            append("    ").append(variable).append('=').append(candidate).append('\n')
        }
        append("else\n")
        append("    printf '%s\\n' ").append(ShellCommand.quote(notFound)).append(" >&2\n")
        append("    exit 127\n")
        append("fi")
    }
}

/**
 * One SSH exec command. Non-PTY commands carry their script on stdin as
 * `/bin/sh -s`, so the account's login shell never re-parses it. A PTY needs
 * terminal input and tty echo, so it keeps `/bin/sh -c` with SSH-shell-safe quoting and
 * has no EOF delimiter to switch to stdin.
 */
internal data class RemoteCommand(val command: String, val stdin: ByteArray? = null) {
    /** User-supplied commands and test literals that are already shell strings. */
    companion object {
        fun raw(s: String): RemoteCommand = RemoteCommand(s)
    }
}

/** POSIX quoting and `/bin/sh -c` assembly for remote commands. */
internal object ShellCommand {
    /** The only POSIX single-quote implementation in the app. */
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * OpenSSH hands the command to the account's shell first. Fish interprets
     * backslashes even in single quotes, unlike POSIX sh. Escape both quotes
     * and backslashes outside single-quoted segments, where both agree.
     */
    fun pty(payload: String): RemoteCommand = RemoteCommand(buildString {
        append("/bin/sh -c '")
        for (character in payload) {
            if (character == '\\' || character == '\'') {
                append('\'').append('\\').append(character).append('\'')
            } else {
                append(character)
            }
        }
        append('\'')
    })

    /**
     * Byte-exact octal escapes for a value embedded in a PTY shell string.
     * Backslashes, quotes and spaces survive POSIX and fish single quoting; the
     * receiving `printf %b` restores the bytes. No embedded value can alter quoting.
     */
    fun octalBytes(value: String): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val n = byte.toInt() and 0xFF
            append("\\0")
            append((n shr 6) and 7).append((n shr 3) and 7).append(n and 7)
        }
    }

    /** Renders `"$bin" <session> <quoted argv…>` without an `exec` prefix. */
    fun call(cli: RemoteCli, argv: List<String>, session: String? = null): String = buildString {
        append('"').append('$').append(cli.variable).append('"')
        if (session != null) {
            append(' ').append(quote("--session")).append(' ').append(quote(session))
        }
        for (arg in argv) append(' ').append(quote(arg))
    }

    /** Runs [argv] via `exec`, after the resolver and optional [prelude]. */
    fun exec(
        cli: RemoteCli,
        argv: List<String>,
        session: String? = null,
        prelude: String? = null,
        viaStdin: Boolean = true,
    ): RemoteCommand = render(wrap(cli, "exec " + call(cli, argv, session), prelude), viaStdin)

    /** Runs a caller-supplied shell body after the resolver and optional [prelude]. */
    fun script(
        cli: RemoteCli,
        body: String,
        prelude: String? = null,
        viaStdin: Boolean = true,
    ): RemoteCommand = render(wrap(cli, body, prelude), viaStdin)

    private fun render(payload: String, viaStdin: Boolean): RemoteCommand =
        if (viaStdin) RemoteCommand("/bin/sh -s", payload.toByteArray(Charsets.UTF_8))
        else pty(payload)

    private fun wrap(cli: RemoteCli, body: String, prelude: String?): String = buildString {
        append(cli.resolver).append('\n')
        if (prelude != null) append(prelude).append('\n')
        append(body)
    }
}

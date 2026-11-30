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

/** POSIX quoting and `/bin/sh -c` assembly for remote commands. */
internal object ShellCommand {
    /** The only POSIX single-quote implementation in the app. */
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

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
    ): String = "/bin/sh -c " + quote(wrap(cli, "exec " + call(cli, argv, session), prelude))

    /** Runs a caller-supplied shell body after the resolver and optional [prelude]. */
    fun script(cli: RemoteCli, body: String, prelude: String? = null): String =
        "/bin/sh -c " + quote(wrap(cli, body, prelude))

    private fun wrap(cli: RemoteCli, body: String, prelude: String?): String = buildString {
        append(cli.resolver).append('\n')
        if (prelude != null) append(prelude).append('\n')
        append(body)
    }
}

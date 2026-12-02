package dev.kaspy.herdr

import org.connectbot.terminal.TerminalLinkRow
import org.connectbot.terminal.strictTerminalFileLinkAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalFileLinkTest {
    @Test fun parsesFileUrisAndPlainPathsWithOptionalLineNumbers() {
        assertEquals(
            TerminalFileLink("/home/user/repo/Main.kt", absolute = true, line = null),
            TerminalFileLink.parse("file:///home/user/repo/Main.kt", osc8 = true),
        )
        assertEquals(
            TerminalFileLink("/home/user/my file.kt", absolute = true, line = 42),
            TerminalFileLink.parse("file://remote-host/home/user/my%20file.kt#L42-L50", osc8 = true),
        )
        assertEquals(
            TerminalFileLink("/repo/a+b.kt", absolute = true, line = 55),
            TerminalFileLink.parse("file:///repo/a+b.kt:55:4", osc8 = false),
        )
        assertEquals(
            TerminalFileLink("app/src/Main.kt", absolute = false, line = 120),
            TerminalFileLink.parse("app/src/Main.kt:120:8"),
        )
        assertEquals(
            TerminalFileLink("README.md", absolute = false, line = 12),
            TerminalFileLink.parse("./README.md#L12"),
        )
        assertEquals(
            TerminalFileLink("/etc/hosts", absolute = true, line = null),
            TerminalFileLink.parse("/etc/hosts"),
        )

        listOf(
            "https://example.test/a/b",
            "ssh://host/path",
            "file:///tmp/%0Aevil",
            "file://user@host/tmp/a",
            "file:///tmp/a?x=1",
            "file:///",
            "/",
            "../secret.txt",
            "/repo/../etc/passwd",
            "~/Projects/app.kt",
            "app/src/\u202EMain.kt",
            "app\\src\\Main.kt",
        ).forEach {
            assertNull(it, TerminalFileLink.parse(it))
        }
        // OSC 8 links require an explicit file:// URI.
        assertNull(TerminalFileLink.parse("app/src/Main.kt", osc8 = true))
        assertNull(TerminalFileLink.parse("/etc/hosts", osc8 = true))
    }

    @Test fun resolvesRelativeInRootAndOutOfRootAbsoluteTargets() {
        val root = "/home/user/repo"
        assertEquals(
            ResolvedTerminalFileTarget(root, listOf("app", "src", "Main.kt"), 42),
            TerminalFileLink.resolveInRoot(root, TerminalFileLink("app/src/Main.kt", absolute = false, line = 42)),
        )
        assertEquals(
            ResolvedTerminalFileTarget(root, listOf("docs", "guide.md"), 10),
            TerminalFileLink.resolveInRoot(root, TerminalFileLink("/home/user/repo/docs/guide.md", absolute = true, line = 10)),
        )
        assertEquals(
            ResolvedTerminalFileTarget(root, emptyList(), null),
            TerminalFileLink.resolveInRoot(root, TerminalFileLink(root, absolute = true, line = null)),
        )
        assertEquals(
            ResolvedTerminalFileTarget("/tmp", listOf("build.log"), 9),
            TerminalFileLink.resolveInRoot(root, TerminalFileLink("/tmp/build.log", absolute = true, line = 9)),
        )
    }

    @Test fun detectsPlainTerminalFileLinksAndRejectsProseOrClippedTokens() {
        val text = "Check (app/src/Main.kt:42), `docs/live-voice.md`, --file=/tmp/out.log, MainActivity.kt:18. \u0000"
        assertEquals("app/src/Main.kt:42", hit(0, text.indexOf("Main.kt"), row(text)))
        assertEquals("docs/live-voice.md", hit(0, text.indexOf("live-voice"), row(text)))
        assertEquals("/tmp/out.log", hit(0, text.indexOf("out.log"), row(text)))
        assertEquals("MainActivity.kt:18", hit(0, text.indexOf("MainActivity"), row(text)))

        assertEquals("./README.md", hit(0, 4, row("see ./README.md ")))
        assertEquals("app/src/main", hit(0, 6, row("dir app/src/main ")))
        assertEquals("docs/", hit(0, 2, row("docs/ ")))
        assertEquals("file:///tmp/test.kt#L9", hit(0, 8, row("file:///tmp/test.kt#L9 ")))

        // Reject common prose, dates, domains, flags, URLs, home-relative paths, and clipped rows.
        assertNull(hit(0, 4, row("pick yes/no ")))
        assertNull(hit(0, 4, row("use and/or ")))
        assertNull(hit(0, 5, row("date 2026/12/01 ")))
        assertNull(hit(0, 5, row("host example.com:443 ")))
        assertNull(hit(0, 5, row("call obj.method ")))
        assertNull(hit(0, 5, row("open https://example.test/a/b ")))
        assertNull(hit(0, 5, row("home ~/Projects/a.kt ")))
        assertNull(hit(0, 5, row("bad ../secret.txt ")))
        assertNull(hit(0, 5, row("app/src/Main.kt"))) // No terminator at end of physical row.
    }

    @Test fun joinsFileLinksAcrossNativeSoftWrapsAndTuiWraps() {
        val first = row("open app/src/main/ja", soft = true)
        val second = row("va/Main.kt:42 \u0000")
        assertEquals("app/src/main/java/Main.kt:42", hit(0, 10, first, second))
        assertEquals("app/src/main/java/Main.kt:42", hit(1, 4, first, second))
        assertNull(hit(0, 10, first))

        // Native soft wrap ending right at the row edge when the next row starts with a boundary.
        assertEquals(
            "app/src/main/Main.kt",
            hit(0, 8, row("app/src/main/Main.kt", soft = true), row(" next line          ")),
        )

        // Flush TUI/multiplexer redraw wrap (softWrapped = false).
        assertEquals("app/src/main/java/Main.kt:42", hit(0, 10, first.copy(softWrapped = false), second))
        assertEquals("app/src/main/java/Main.kt:42", hit(1, 4, first.copy(softWrapped = false), second))

        // Multi-line indented TUI wrap (Claude/Codex/OpenCode/Herdr bullet list).
        val indented = arrayOf(
            row("  • Updated third_party/termlib/src/main/ja"),
            row("    va/org/connectbot/terminal/ImeInputVie "),
            row("    w.kt:198                               "),
        )
        assertEquals("third_party/termlib/src/main/java/org/connectbot/terminal/ImeInputView.kt:198", hit(0, 16, *indented))
        assertEquals("third_party/termlib/src/main/java/org/connectbot/terminal/ImeInputView.kt:198", hit(1, 10, *indented))
        assertEquals("third_party/termlib/src/main/java/org/connectbot/terminal/ImeInputView.kt:198", hit(2, 6, *indented))

        // Box-bordered TUI wrap.
        val boxed = arrayOf(
            row("│ app/src/main/java/dev/kaspy/herdr/Main │"),
            row("│ Activity.kt:42                         │"),
        )
        assertEquals("app/src/main/java/dev/kaspy/herdr/MainActivity.kt:42", hit(0, 10, *boxed))
        assertEquals("app/src/main/java/dev/kaspy/herdr/MainActivity.kt:42", hit(1, 5, *boxed))

        // Side-by-side panes never leak across the vertical pane divider.
        val split = arrayOf(
            row("See app/src/main/java/dev/ka │ other/pane.kt "),
            row("spy/Main.kt                  │ more/text.kt  "),
        )
        assertEquals("app/src/main/java/dev/kaspy/Main.kt", hit(0, 10, *split))
        assertEquals("app/src/main/java/dev/kaspy/Main.kt", hit(1, 4, *split))

        // Word-wrapped at slash or hyphen with trailing margin.
        val slashWrap = arrayOf(
            row("  third_party/termlib/src/main/         "),
            row("  java/org/connectbot/ImeInputView.kt   "),
        )
        assertEquals("third_party/termlib/src/main/java/org/connectbot/ImeInputView.kt", hit(0, 10, *slashWrap))
        assertEquals("third_party/termlib/src/main/java/org/connectbot/ImeInputView.kt", hit(1, 10, *slashWrap))

        val hyphenWrap = arrayOf(
            row("  See docs/terminal-file-link-          "),
            row("  wrapping-design.md                    "),
        )
        assertEquals("docs/terminal-file-link-wrapping-design.md", hit(0, 10, *hyphenWrap))
        assertEquals("docs/terminal-file-link-wrapping-design.md", hit(1, 6, *hyphenWrap))

        // Wrapped inside parentheses and split at '.', ':', '/', or extension tail.
        val parens = arrayOf(
            row("● Read(app/src/main/java/dev/kaspy/herdr/M "),
            row("       ainActivity.kt)                     "),
        )
        assertEquals("app/src/main/java/dev/kaspy/herdr/MainActivity.kt", hit(0, 12, *parens))
        assertEquals("app/src/main/java/dev/kaspy/herdr/MainActivity.kt", hit(1, 10, *parens))

        assertEquals(
            "app/src/main/java/Main.kt:42",
            hit(0, 8, row("app/src/main/java/Main.kt"), row(":42                      ")),
        )
        assertEquals(
            "app/src/main/java/Main.kt",
            hit(0, 8, row("app/src/main/java/Main."), row("kt                     ")),
        )
        assertEquals(
            "app/src/main/java/Button.tsx",
            hit(0, 8, row("app/src/main/java/Button.ts"), row("x                          ")),
        )
        assertEquals(
            "app/src/main/java/Main.kt",
            hit(0, 8, row("See app/src/main"), row("/java/Main.kt   ")),
        )
        assertEquals("app/src/Main.kt", hit(0, 5, row("│app/src/Main.kt│ ")))
        assertEquals("app/src/Main.kt", hit(0, 5, row("**app/src/Main.kt** ")))
    }

    @Test fun doesNotFalselyJoinSeparateLinesOrProseBeforePaths() {
        // Prose word ending at column edge must not glue onto a standalone path on the next row.
        val proseBeforePath = arrayOf(
            row("Please check the updated terminal file"),
            row("app/src/main/java/Main.kt             "),
        )
        assertEquals("app/src/main/java/Main.kt", hit(1, 5, *proseBeforePath))
        assertNull(hit(0, 35, *proseBeforePath))

        val labelBeforePath = arrayOf(
            row("Please check the modified file:"),
            row("app/src/main/java/Main.kt      "),
        )
        assertEquals("app/src/main/java/Main.kt", hit(1, 5, *labelBeforePath))

        // Consecutive complete file paths (e.g. git diff --name-only) stay distinct even at exact width.
        val fileList = arrayOf(
            row("app/src/main/java/dev/kaspy/herdr/Main.kt"),
            row("app/src/main/java/dev/kaspy/herdr/Test.kt"),
            row("                                         "),
        )
        assertEquals("app/src/main/java/dev/kaspy/herdr/Main.kt", hit(0, 10, *fileList))
        assertEquals("app/src/main/java/dev/kaspy/herdr/Test.kt", hit(1, 10, *fileList))

        // Short ls -F directories do not merge across lines.
        val dirList = arrayOf(
            row("app/                                    "),
            row("docs/                                   "),
        )
        assertEquals("app/", hit(0, 1, *dirList))
        assertEquals("docs/", hit(1, 1, *dirList))

        // Sentence-ending period after a complete file path must not absorb the next line.
        val sentenceEnd = arrayOf(
            row("See app/src/Main.kt."),
            row("Next sentence       "),
        )
        assertEquals("app/src/Main.kt", hit(0, 6, *sentenceEnd))

        // Complete paths followed by ordinary words on the next line must not merge.
        val pathBeforeDone = arrayOf(
            row("./src/Main.kt"),
            row("Done         "),
        )
        assertEquals("./src/Main.kt", hit(0, 6, *pathBeforeDone))
        assertNull(hit(1, 1, *pathBeforeDone))

        val pathBeforeLowerWord = arrayOf(
            row("./src/Main.kt"),
            row("done         "),
        )
        assertEquals("./src/Main.kt", hit(0, 6, *pathBeforeLowerWord))
        assertNull(hit(1, 1, *pathBeforeLowerWord))

        val linePathBeforeWord = arrayOf(
            row("./src/Main.kt:12"),
            row("Done            "),
        )
        assertEquals("./src/Main.kt:12", hit(0, 6, *linePathBeforeWord))

        val extensionlessPathBeforeWord = arrayOf(
            row("./src/Main"),
            row("Done      "),
        )
        assertEquals("./src/Main", hit(0, 6, *extensionlessPathBeforeWord))
    }

    private fun row(text: String, soft: Boolean = false) = TerminalLinkRow(text, soft)
    private fun hit(r: Int, c: Int, vararg rows: TerminalLinkRow) =
        strictTerminalFileLinkAt(r, c, rows.size) { rows[it] }?.url
}

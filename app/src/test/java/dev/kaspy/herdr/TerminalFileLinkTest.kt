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

    @Test fun joinsFileLinksOnlyAcrossNativeSoftWraps() {
        val first = row("open app/src/main/ja", soft = true)
        val second = row("va/Main.kt:42 \u0000")
        assertEquals("app/src/main/java/Main.kt:42", hit(0, 10, first, second))
        assertEquals("app/src/main/java/Main.kt:42", hit(1, 4, first, second))
        assertNull(hit(0, 10, first))
        assertNull(hit(0, 10, first.copy(softWrapped = false), second))
    }

    private fun row(text: String, soft: Boolean = false) = TerminalLinkRow(text, soft)
    private fun hit(r: Int, c: Int, vararg rows: TerminalLinkRow) =
        strictTerminalFileLinkAt(r, c, rows.size) { rows[it] }?.url
}

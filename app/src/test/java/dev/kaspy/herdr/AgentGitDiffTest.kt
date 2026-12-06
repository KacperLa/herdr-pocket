package dev.kaspy.herdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentGitDiffTest {
    private fun framed(
        branch: String = "main",
        top: String = "/repo",
        prefix: String = "",
        hasHead: Boolean = true,
        untracked: List<String> = emptyList(),
        diff: String = "",
    ): ByteArray {
        val meta = buildString {
            append("HERDR_GIT_DIFF_V1\n")
            append("BRANCH:").append(branch).append('\n')
            append("TOP:").append(top).append('\n')
            append("PREFIX:").append(prefix).append('\n')
            append("HAS_HEAD:").append(if (hasHead) "1" else "0").append('\n')
            append('\u001E').append("UNTRACKED\n")
            for (path in untracked) append(path).append('\n')
            append('\u001E').append("DIFF\n")
            append(diff)
        }
        return meta.toByteArray(Charsets.UTF_8)
    }

    @Test fun commandValidatesFolderQuotesSafelyAndUsesReadOnlyGitFlags() {
        assertNull(AgentGitDiff.command("relative/path", GitDiffMode.ALL))
        assertNull(AgentGitDiff.command("/repo/../etc", GitDiffMode.ALL))
        assertNull(AgentGitDiff.command("/repo\nrm -rf /", GitDiffMode.ALL))

        val cmd = checkNotNull(AgentGitDiff.command("/home/user/my's repo", GitDiffMode.ALL))
        assertEquals("/bin/sh -s", cmd.command)
        val body = checkNotNull(cmd.stdin).toString(Charsets.UTF_8)
        assertTrue(body.contains("--no-ext-diff"))
        assertTrue(body.contains("--no-textconv"))
        assertTrue(body.contains("color.ui=false"))
        assertTrue(body.contains("core.quotepath=false"))
        assertTrue(body.contains("ls-files --others --exclude-standard -- ."))
        assertTrue(body.contains("HEAD -- ."))
        assertTrue(body.contains("hash-object -t tree /dev/null"))
        assertTrue(body.contains("run_capped"))
        assertFalse(body.contains("| head -c "))
        assertFalse(body.contains("| head -n "))

        val stagedCmd = checkNotNull(AgentGitDiff.command("/repo/sub", GitDiffMode.STAGED))
        val stagedBody = checkNotNull(stagedCmd.stdin).toString(Charsets.UTF_8)
        assertTrue(stagedBody.contains("--cached -- ."))
        assertFalse(stagedBody.contains("ls-files --others"))

        val unstagedCmd = checkNotNull(AgentGitDiff.command("/repo/sub", GitDiffMode.UNSTAGED))
        val unstagedBody = checkNotNull(unstagedCmd.stdin).toString(Charsets.UTF_8)
        assertTrue(unstagedBody.contains("diff --no-ext-diff --no-textconv -- ."))
        assertTrue(unstagedBody.contains("ls-files --others"))
    }

    @Test fun classifiesNotARepoMissingDirMissingGitAndMalformedOutput() {
        assertEquals(GitDiffResponse.NotARepo,
            AgentGitDiff.parseResponse(ByteArray(0), AgentGitDiff.EXIT_NOT_A_REPO, GitDiffMode.ALL))

        val missing = AgentGitDiff.parseResponse(ByteArray(0), AgentGitDiff.EXIT_DIR_MISSING, GitDiffMode.ALL)
        assertTrue(missing is GitDiffResponse.Failure && !missing.canRetry)

        val noGit = AgentGitDiff.parseResponse(ByteArray(0), AgentGitDiff.EXIT_GIT_NOT_FOUND, GitDiffMode.ALL)
        assertTrue(noGit is GitDiffResponse.Failure && !noGit.canRetry)

        val bad = AgentGitDiff.parseResponse("unexpected".toByteArray(), 0, GitDiffMode.ALL)
        assertTrue(bad is GitDiffResponse.Failure && bad.canRetry)

        val failed = AgentGitDiff.parseResponse(ByteArray(0), 2, GitDiffMode.ALL)
        assertTrue(failed is GitDiffResponse.Failure && failed.canRetry)
    }

    @Test fun parsesModifiedAddedDeletedRenamedBinaryAndSpacedFilesWithLineNumbers() {
        val diff = """
            diff --git a/src/my file.kt b/src/my file.kt
            index 1111111..2222222 100644
            --- a/src/my file.kt	
            +++ b/src/my file.kt	
            @@ -10,3 +10,4 @@ fun greet() {
             val a = 1
            -val b = 2
            +val b = 3
            +val c = 4
            \ No newline at end of file
            diff --git a/new.txt b/new.txt
            new file mode 100644
            index 0000000..3333333
            --- /dev/null
            +++ b/new.txt
            @@ -0,0 +1 @@
            +hello	world
            diff --git a/old.txt b/old.txt
            deleted file mode 100644
            index 4444444..0000000
            --- a/old.txt
            +++ /dev/null
            @@ -1 +0,0 @@
            -goodbye
            diff --git a/before.kt b/after.kt
            similarity index 90%
            rename from before.kt
            rename to after.kt
            diff --git a/icon.png b/icon.png
            index 1234567..89abcde 100644
            Binary files a/icon.png and b/icon.png differ
        """.trimIndent() + "\n"

        val parsed = AgentGitDiff.parseResponse(
            framed(branch = "feat/diff", top = "/repo", prefix = "app/src/", untracked = listOf("scratch.txt"), diff = diff),
            exitStatus = 0,
            mode = GitDiffMode.ALL,
        ) as GitDiffResponse.Ready

        val summary = parsed.summary
        assertEquals("feat/diff", summary.branch)
        assertEquals("/repo", summary.repoRoot)
        assertEquals("app/src", summary.relativeDir)
        assertEquals(listOf("scratch.txt"), summary.untracked)
        assertFalse(summary.truncated)
        assertFalse(summary.untrackedTruncated)
        assertEquals(5, summary.files.size)
        assertEquals(3, summary.totalAdditions)
        assertEquals(2, summary.totalDeletions)

        val mod = summary.files[0]
        assertEquals("src/my file.kt", mod.displayPath)
        assertEquals(GitDiffFileStatus.MODIFIED, mod.status)
        assertEquals(2, mod.additions)
        assertEquals(1, mod.deletions)
        assertEquals(1, mod.hunks.size)
        val lines = mod.hunks.single().lines
        assertEquals(GitDiffLine(GitDiffLineKind.CONTEXT, 10, 10, "val a = 1"), lines[0])
        assertEquals(GitDiffLine(GitDiffLineKind.DELETE, 11, null, "val b = 2"), lines[1])
        assertEquals(GitDiffLine(GitDiffLineKind.ADD, null, 11, "val b = 3"), lines[2])
        assertEquals(GitDiffLine(GitDiffLineKind.ADD, null, 12, "val c = 4"), lines[3])
        assertEquals(GitDiffLine(GitDiffLineKind.META, null, null, "\\ No newline at end of file"), lines[4])

        val added = summary.files[1]
        assertEquals("new.txt", added.displayPath)
        assertEquals(GitDiffFileStatus.ADDED, added.status)
        assertEquals("hello\tworld", added.hunks.single().lines.single().text)

        val deleted = summary.files[2]
        assertEquals("old.txt", deleted.displayPath)
        assertEquals(GitDiffFileStatus.DELETED, deleted.status)

        val renamed = summary.files[3]
        assertEquals("before.kt → after.kt", renamed.displayPath)
        assertEquals(GitDiffFileStatus.RENAMED, renamed.status)
        assertTrue(renamed.hunks.isEmpty())

        val bin = summary.files[4]
        assertEquals("icon.png", bin.displayPath)
        assertTrue(bin.binary)
    }

    @Test fun handlesLargeTruncatedDiffAndUntrackedLimitAndSanitizesBidiControls() {
        val bigLine = "+" + "a".repeat(200) + "\n"
        val bigDiff = buildString {
            append("diff --git a/big.txt b/big.txt\n")
            append("--- a/big.txt\n")
            append("+++ b/big.txt\n")
            append("@@ -0,0 +1,3000 @@\n")
            repeat(2800) { append(bigLine) }
        }
        val manyUntracked = (1..205).map { "file-$it.txt" }
        val payload = framed(
            branch = "main\u202Eevil",
            top = "/repo",
            untracked = manyUntracked,
            diff = bigDiff,
        )
        val parsed = AgentGitDiff.parseResponse(payload, 0, GitDiffMode.ALL) as GitDiffResponse.Ready
        assertEquals("mainevil", parsed.summary.branch)
        assertTrue(parsed.summary.truncated)
        assertTrue(parsed.summary.untrackedTruncated)
        assertEquals(AgentGitDiff.MAX_UNTRACKED, parsed.summary.untracked.size)
        assertNotNull(parsed.summary.files.singleOrNull())
        assertTrue(parsed.summary.files.single().additions > 2000)
    }
}

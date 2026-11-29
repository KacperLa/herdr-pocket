package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class AgentFilesTest {
    @Test fun uploadPickerIsBoundToTheExactDirectory() {
        val saved = FilesUploadAnchor("/work", listOf("one"), "/work/one")
        assertTrue(saved.matches("/work", listOf("one"), "/work/one"))
        assertFalse(saved.matches("/work", listOf("two"), "/work/two"))
        assertFalse(saved.matches("/other", listOf("one"), "/other/one"))
        assertFalse(saved.matches("/work", listOf("one"), null))
        assertFalse(saved.matches("/work", listOf("one"), "/work/One"))
    }

    @Test fun reportsAnInterruptedPickerDifferentlyFromAnUnconfirmedTransfer() {
        assertEquals(FilesUploadInterruption.CONNECTION_LOST_BEFORE_TRANSFER,
            FilesUploadInterruption.onConnectionLoss(active=true, transportRequested=false))
        assertEquals(FilesUploadInterruption.CONNECTION_LOST_DURING_TRANSFER,
            FilesUploadInterruption.onConnectionLoss(active=true, transportRequested=true))
        assertNull(FilesUploadInterruption.onConnectionLoss(active=false, transportRequested=false))
        assertEquals(FilesUploadInterruption.PICKER_ROUTE_EXPIRED,
            FilesUploadInterruption.onPickerWithoutRoute(hasDocument=true))
        assertNull(FilesUploadInterruption.onPickerWithoutRoute(hasDocument=false))
    }

    @Test fun newFolderRequiresOneLiteralNonblankName() {
        for (name in listOf("Work files", "literal [1]*?", " trailing space ", "📁")) {
            assertTrue(name, AgentFiles.newFolderName(name))
        }
        for (name in listOf("", "   ", ".", "..", "nested/folder", "line\nbreak", "x".repeat(1025))) {
            assertFalse(name, AgentFiles.newFolderName(name))
        }
    }

    @Test fun clipboardUsesTheRawAbsoluteRemotePath() {
        assertEquals("/", AgentFiles.clipboardPath("/"))
        assertEquals("/file", AgentFiles.clipboardPath("/", "file"))
        assertEquals("/work/sub folder", AgentFiles.clipboardPath("/work/sub folder/"))
        val name = """ literal [1]*? \ file """
        assertEquals("/work/$name", AgentFiles.clipboardPath("/work", name))
        assertNull(AgentFiles.clipboardPath(null, "file"))
        assertNull(AgentFiles.clipboardPath("relative", "file"))
        assertNull(AgentFiles.clipboardPath("/work", "../other"))
    }

    private fun snapshot(rows: String, panes: String = "") = """
        {"result":{"type":"session_snapshot","snapshot":{"agents":[$rows],"panes":[$panes]}}}
    """.trimIndent()

    private val shell = """{"terminal_id":"term_shell","workspace_id":"w1","tab_id":"t1","pane_id":"p1",
        "cwd":"/project","foreground_cwd":"/project/after cd","focused":false}"""

    private val first = """{"terminal_id":"term_a","cwd":"/workspace","foreground_cwd":"/workspace/actual project "}"""
    private val second = """{"terminal_id":"term_b","cwd":"/other","foreground_cwd":"/other"}"""

    @Test fun choosesExactAgentAndRawLivePath() {
        val json = snapshot("$first,$second")
        assertEquals("/workspace/actual project ", AgentFiles.root(json, "term_a"))
        assertEquals("/other", AgentFiles.root(json, "term_b"))
        assertNull(AgentFiles.root(json, "missing"))
        assertNull(AgentFiles.root(snapshot("$first,$first"), "term_a"))
    }

    @Test fun usesTheExplicitCwdWhenTheLivePathIsMissing() {
        assertEquals("/workspace",
            AgentFiles.root(snapshot("""{"terminal_id":"term_a","cwd":"/workspace"}"""), "term_a"))
        val legacy = """{"pocket_legacy":true,"agent_list":{"result":{"type":"agent_list","agents":[$first]}}}"""
        assertEquals("/workspace/actual project ", AgentFiles.root(legacy, "term_a"))
        assertNull(AgentFiles.root(snapshot("""{"terminal_id":"term_a","cwd":"relative"}"""), "term_a"))
    }

    @Test fun ignoresAnErrorReplyAndBareAgentListRoot() {
        assertNull(AgentFiles.root("""{"error":{"code":"server_not_running","message":"not running"}}""", "term_a"))
        assertNull(AgentFiles.root("""{"result":{"type":"agent_list","agents":[$first]}}""", "term_a"))
    }

    @Test fun resolvesAgentlessShellFromTheExactPaneAfterCd() {
        val otherFocused="""{"terminal_id":"term_other","cwd":"/other","foreground_cwd":"/other/live","focused":true}"""
        val current=snapshot(first,"$otherFocused,$shell")
        assertEquals("/project/after cd",AgentFiles.root(current,"term_shell"))
        assertEquals("/workspace/actual project ",AgentFiles.root(current,"term_a"))
        assertNull(AgentFiles.root(current,"term_unknown"))
        assertNull(AgentFiles.root(snapshot(first,"$shell,$shell"),"term_shell"))
        assertNull(AgentFiles.root(snapshot("",shell.replace("/project","relative")),"term_shell"))
    }

    @Test fun paneOnlyShellUsesTheLivePathAndRejectsMisTypedRows() {
        val legacy="""{"pocket_legacy":true,
            "agent_list":{"result":{"type":"agent_list","agents":[]}},
            "pane_list":{"result":{"type":"pane_list","panes":[$shell]}}}"""
        assertEquals("/project/after cd",AgentFiles.root(legacy,"term_shell"))
        assertNull(AgentFiles.root(legacy.replace("pane_list\",\"panes", "agent_list\",\"panes"),"term_shell"))
    }

    @Test fun onlyReconcilesAgentAndPaneRowsThatAgreeOnTheirRoutingIdentity() {
        val matching="""{"terminal_id":"term_shell","workspace_id":"w1","tab_id":"t1","pane_id":"p1",
            "cwd":"/old","foreground_cwd":"/old/path"}"""
        assertEquals("/project/after cd",AgentFiles.root(snapshot(matching,shell),"term_shell"))
        assertNull(AgentFiles.root(snapshot(matching.replace("p1","other"),shell),"term_shell"))
        assertNull(AgentFiles.root(snapshot(matching.replace("\"cwd\"", "\"launch_pending\":true,\"cwd\""),shell),"term_shell"))
    }

    @Test fun rejectsTraversalAndQuotesRemoteGlobs() {
        for (name in listOf("", ".", "..", "a/b", "\u0000", "\u202e")) assertFalse(AgentFiles.entryName(name))
        assertNull(AgentFiles.absolute("/workspace/../other"))
        assertFalse(AgentFiles.contains("/root", "/roots/x"))
        assertTrue(AgentFiles.contains("/root", "/root/x"))
        assertEquals("/root/a\\*b\\?c\\\\d", AgentFiles.literal("/root/a*b?c\\d"))
    }

    @Test fun routeReplacementCancelsAnUncommittedSaveButNotAnAlreadyFinishedSave() {
        val stale=FileSaveGate()
        assertTrue(stale.canWrite)
        assertTrue(stale.cancel())
        assertFalse(stale.canWrite)
        assertFalse(stale.commit())
        assertFalse(stale.committed)
        val prior=FileSaveGate()
        assertTrue(prior.commit())
        assertFalse(prior.cancel())
        assertFalse(prior.canWrite)
        assertTrue(prior.committed)
    }

    @Test fun backReturnsOneLayerAtATime() {
        assertEquals(FilesBackAction.MENU, filesBackAction(false, false, true, false))
        assertEquals(FilesBackAction.MENU, filesBackAction(true, false, false, false))
        assertEquals(FilesBackAction.PARENT, filesBackAction(true, true, false, false))
        assertEquals(FilesBackAction.FOLDER_CONTENTS, filesBackAction(true, false, false, true))
        assertEquals(FilesBackAction.FOLDER_CONTENTS, filesBackAction(true, true, false, true))
        assertEquals(FilesBackAction.CANCEL_READ, filesBackAction(true, true, true, false))
    }
}

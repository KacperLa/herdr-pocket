package dev.kaspy.herdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesModeTest {
    private val entry = AgentFileEntry("notes.txt", isDirectory = false)
    private fun open(view: FilesView, folder: String? = "/work") =
        FilesMode.Open(folder, FilesListing.Read(listOf(entry), canGoBack = true), view = view)

    @Test fun onlyAnIdleBrowsingViewAllowsFolderActions() {
        assertFalse(FilesMode.Closed.canAct())
        assertFalse(open(FilesView.Loading).canAct())
        assertFalse(open(FilesView.Failed("no", canRetry = true)).canAct())
        assertFalse(open(FilesView.Viewing(FilesContent.Text(AgentFilePreview("notes.txt", "body")))).canAct())
        assertTrue(open(FilesView.Browsing()).canAct())
    }

    @Test fun aPromptOrTransferBlocksActionsUntilItClears() {
        val prompt = AgentFileDeletePrompt("notes.txt", "/work", directory = false)
        assertFalse(open(FilesView.Browsing(prompt = FilesPrompt.Delete(prompt))).canAct())
        for (transfer in FilesTransfer.entries) {
            assertFalse(transfer.name, open(FilesView.Browsing(transfer = transfer)).canAct())
        }
        val idle = open(FilesView.Browsing(prompt = FilesPrompt.Delete(prompt)))
        assertTrue(idle.copy(view = FilesView.Browsing()).canAct())
    }

    @Test fun repeatedActionChecksAreStable() {
        val browsing = open(FilesView.Browsing())
        val results = List(3) { browsing.canAct() }
        assertEquals(listOf(true, true, true), results)
        val viewing = open(FilesView.Viewing(FilesContent.Unrenderable("blob")))
        assertEquals(listOf(false, false, false), List(3) { viewing.canAct() })
    }

    @Test fun busyOnlyWhileTransferringOrDownloading() {
        assertFalse(FilesMode.Closed.isBusy())
        assertFalse(open(FilesView.Loading).isBusy())
        assertFalse(open(FilesView.Browsing()).isBusy())
        assertTrue(open(FilesView.Browsing(transfer = FilesTransfer.UPLOAD)).isBusy())
        assertTrue(open(FilesView.Browsing(transfer = FilesTransfer.DELETE)).isBusy())
        assertTrue(open(FilesView.Browsing(transfer = FilesTransfer.MKDIR)).isBusy())
        val content = FilesContent.Text(AgentFilePreview("notes.txt", "body"))
        assertTrue(open(FilesView.Viewing(content, downloading = true)).isBusy())
        assertFalse(open(FilesView.Viewing(content, downloading = false)).isBusy())
    }

    @Test fun theFolderListingOutlivesEveryView() {
        val views = listOf(
            FilesView.Loading,
            FilesView.Failed("no", canRetry = true),
            FilesView.Browsing(),
            FilesView.Viewing(FilesContent.Unrenderable("blob")),
        )
        for (view in views) {
            val state = open(view)
            assertEquals("/work", state.folder)
            assertEquals(listOf(entry), state.entries)
            assertTrue(state.canGoBack)
            assertSame(view, state.view)
        }
    }

    @Test fun aViewedDocumentCarriesExactlyOneContentFact() {
        val text = FilesContent.Text(AgentFilePreview("notes.txt", "body", truncated = true))
        val state = open(FilesView.Viewing(text, downloading = true, downloadMessage = "Saving…"))
        val view = state.view as FilesView.Viewing
        assertSame(text, view.content)
        assertTrue(view.downloading)
        assertEquals("Saving…", view.downloadMessage)
        assertTrue(view.content is FilesContent.Text)
        assertFalse(view.content is FilesContent.Unrenderable)
    }

    @Test fun aFailedViewKeepsTheRetryAnswer() {
        val retryable = open(FilesView.Failed("busy", canRetry = true)).view as FilesView.Failed
        val finalFailure = open(FilesView.Failed("no terminal", canRetry = false)).view as FilesView.Failed
        assertTrue(retryable.canRetry)
        assertFalse(finalFailure.canRetry)
    }

    @Test fun anUnreadListingHidesTheFolderItHasNotListed() {
        val unread = open(FilesView.Viewing(FilesContent.Unrenderable("blob"))).copy(listing = FilesListing.Unread)
        assertEquals(emptyList<AgentFileEntry>(), unread.entries)
        assertFalse(unread.canGoBack)
        assertEquals("/work", unread.folder)
    }

    @Test fun aDiffViewIsNeverAnIdleFolder() {
        val diff = FilesView.Diff(AgentGitDiffUiState(folder = "/work"))
        assertFalse(open(diff).canAct())
        assertFalse(open(diff).isBusy())
        assertTrue(open(FilesView.Browsing()).canAct())
    }
}

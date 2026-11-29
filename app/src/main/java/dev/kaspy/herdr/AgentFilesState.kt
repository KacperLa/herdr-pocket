package dev.kaspy.herdr

internal data class AgentFileEntry(
    val name: String,
    val isDirectory: Boolean,
    val canOpen: Boolean = true,
    val identity: SftpFileIdentity? = null,
)

internal data class AgentFilePreview(
    val name: String,
    val text: String,
    val truncated: Boolean = false,
    val initialLine: Int? = null,
)

internal data class AgentFileDeletePrompt(val name: String, val folder: String, val directory: Boolean)
internal class AgentNewFolderPrompt(val folder: String)

/** Exactly one viewer fact is present at a time. */
internal sealed interface FilesContent {
    data class Text(val preview: AgentFilePreview) : FilesContent
    data class Unrenderable(val name: String) : FilesContent
}

internal sealed interface FilesPrompt {
    data class Delete(val prompt: AgentFileDeletePrompt) : FilesPrompt
    data class NewFolder(val prompt: AgentNewFolderPrompt) : FilesPrompt
}

internal enum class FilesTransfer { UPLOAD, DELETE, MKDIR }

/** What a fresh browser opens onto. */
internal sealed interface FilesIntent {
    data object Folder : FilesIntent
    data object Diff : FilesIntent
    data class Link(val link: TerminalFileLink) : FilesIntent
}

/** The folder behind the current view; its listing is [Unread] until the browser reads it. */
internal sealed interface FilesListing {
    data object Unread : FilesListing
    data class Read(val entries: List<AgentFileEntry>, val canGoBack: Boolean) : FilesListing
}

/** The folder/listing survives loading, failure and viewing, so Back keeps its existing meaning. */
internal sealed interface FilesMode {
    data object Closed : FilesMode

    data class Open(
        val folder: String?,
        val listing: FilesListing,
        val view: FilesView,
        val notice: String? = null,
    ) : FilesMode
}

/** One exclusive view of an open browser. */
internal sealed interface FilesView {
    data object Loading : FilesView
    data class Failed(val message: String, val canRetry: Boolean) : FilesView
    data class Browsing(val prompt: FilesPrompt? = null, val transfer: FilesTransfer? = null) : FilesView
    data class Viewing(val content: FilesContent, val downloading: Boolean = false, val downloadMessage: String? = null) : FilesView
    data class Diff(val state: AgentGitDiffUiState) : FilesView
}

/** Open, idle folder with no dialog or transfer in flight. */
internal fun FilesMode.canAct(): Boolean {
    val open = this as? FilesMode.Open ?: return false
    val view = open.view as? FilesView.Browsing ?: return false
    return view.prompt == null && view.transfer == null
}

internal fun FilesMode.isBusy(): Boolean {
    val view = (this as? FilesMode.Open)?.view ?: return false
    return view is FilesView.Viewing && view.downloading || view is FilesView.Browsing && view.transfer != null
}

internal val FilesMode.Open.entries: List<AgentFileEntry>
    get() = (listing as? FilesListing.Read)?.entries ?: emptyList()

internal val FilesMode.Open.canGoBack: Boolean
    get() = (listing as? FilesListing.Read)?.canGoBack == true

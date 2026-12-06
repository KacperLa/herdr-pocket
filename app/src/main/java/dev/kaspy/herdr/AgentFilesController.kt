package dev.kaspy.herdr

import android.app.Application
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Opaque Lucid token: only [PocketModel] interprets it. */
internal class FilesRoute(val pty: Any, val address: String, val session: String?, val lucid: Any? = null)

internal class AgentFilesController(
    private val ssh: SshSession,
    private val operations: SshOperationRegistry,
    private val scope: CoroutineScope,
    private val main: Handler,
    private val app: Application,
    private val resolver: ContentResolver,
    private val routeIsCurrent: (FilesRoute) -> Boolean,
    private val rootFor: (FilesRoute, String) -> String?,
) {
    /** [autoDetect] lets the remote side decide between a folder, a file and a link target. */
    private data class FilesRead(
        val parts: List<String>,
        val preview: Boolean = false,
        val autoDetect: Boolean = false,
        val initialLine: Int? = null,
    )

    private class FileDownload(val route: FilesRoute, val root: String, val file: FilesRead) {
        val gate = FileSaveGate()
        var request: SshSession.FileRequest? = null
        var stage: File? = null
        var target: Uri? = null
        var copying = false
        var cleanupStarted = false
    }

    private class FileUpload(val route: FilesRoute, val anchor: FilesUploadAnchor) {
        var request: SshSession.FileRequest? = null
        var foregroundLease: Long? = null
        var pickerLaunched = false
    }

    private class FilesDelete(
        val route: FilesRoute,
        val anchor: FilesUploadAnchor,
        val entry: AgentFileEntry,
        val prompt: AgentFileDeletePrompt,
    )

    private class FilesMkdir(val route: FilesRoute, val anchor: FilesUploadAnchor, val prompt: AgentNewFolderPrompt)

    private var mode by mutableStateOf<FilesMode>(FilesMode.Closed)
    val state: FilesMode get() = mode
    val isOpen: Boolean get() = mode != FilesMode.Closed
    val isBusy: Boolean get() = mode.isBusy()

    private var notice by mutableStateOf<FilesUploadInterruption?>(null)
    val uploadNotice: FilesUploadInterruption? get() = notice

    private var route: FilesRoute? = null
    private var intent: FilesIntent = FilesIntent.Folder
    private var lookup: Long? = null
    private var request: SshSession.FileRequest? = null
    private var root: String? = null
    private var folder = emptyList<String>()
    private var lastRead = FilesRead(emptyList())
    private var downloadableFile: FilesRead? = null
    private var diffLookup: Long? = null

    private var downloadPicker: FileDownload? = null
    private var activeDownload: FileDownload? = null
    private var uploadPicker: FileUpload? = null
    private var activeUpload: FileUpload? = null
    private var pendingDelete: FilesDelete? = null
    private var deleteRequest: SshSession.FileRequest? = null
    private var pendingMkdir: FilesMkdir? = null
    private var mkdirRequest: SshSession.FileRequest? = null

    fun clearUploadNotice() { notice = null }

    /** A pending picker has no reusable route, so surface the interruption instead of sending. */
    fun connectionLostNotice() {
        val upload = activeUpload
        FilesUploadInterruption.onConnectionLoss(upload != null, upload?.request != null)?.let { notice = it }
    }

    fun open(route: FilesRoute?, intent: FilesIntent = FilesIntent.Folder) {
        close()
        this.intent = intent
        if (route == null) {
            mode = FilesMode.Open(
                folder = null, listing = FilesListing.Unread,
                view = when (intent) {
                    FilesIntent.Diff -> FilesView.Diff(AgentGitDiffUiState(
                        folder = "", loading = false,
                        error = "Git diff needs a connected Herdr TUI terminal.", canRetry = false,
                    ))
                    else -> FilesView.Failed("Files needs a connected Herdr TUI terminal.", canRetry = false)
                },
            )
            return
        }
        this.route = route
        mode = FilesMode.Open(
            folder = null, listing = FilesListing.Unread,
            view = if (intent is FilesIntent.Diff) FilesView.Diff(AgentGitDiffUiState(folder = ""))
            else FilesView.Loading,
        )
        resolveRoot()
    }

    private fun current(candidate: FilesRoute): Boolean =
        route === candidate && routeIsCurrent(candidate)

    private fun updateOpen(transform: (FilesMode.Open) -> FilesMode.Open) {
        val open = mode as? FilesMode.Open ?: return
        mode = transform(open)
    }

    private fun updateDiff(transform: (AgentGitDiffUiState) -> AgentGitDiffUiState) {
        updateOpen { open ->
            val state = (open.view as? FilesView.Diff)?.state ?: return@updateOpen open
            open.copy(view = FilesView.Diff(transform(state)))
        }
    }

    private fun fail(message: String, canRetry: Boolean = true) {
        updateOpen { open ->
            if (open.view is FilesView.Diff)
                open.copy(view = FilesView.Diff((open.view as FilesView.Diff).state.copy(
                    loading = false, error = message, canRetry = canRetry,
                )))
            else open.copy(view = FilesView.Failed(message, canRetry))
        }
    }

    private fun beginLoading() {
        updateOpen { open ->
            if (open.view is FilesView.Diff)
                open.copy(view = FilesView.Diff((open.view as FilesView.Diff).state.copy(
                    loading = true, error = null, notARepo = false,
                )))
            else open.copy(view = FilesView.Loading)
        }
    }

    private fun resolveRoot() {
        val route = route ?: return
        if (!current(route)) return
        beginLoading()
        val started = TuiRosterLoad(object : TuiCommandTransport {
            override fun start(command: RemoteCommand) = ssh.listOnTransport(command)
            override fun cancel(id: Long) { operations.take(id); ssh.cancelOperation(id) }
            override fun track(id: Long, handler: (SshOperationResult) -> Unit) {
                check(operations.register(id, handler))
            }
        }).readSnapshot(route.session,
            onSnapshot = { text ->
                lookup = null
                acceptSnapshot(text)
            },
            onFailure = {
                lookup = null
                fail("Herdr did not report a working folder for this terminal.")
            },
            onStarted = { lookup = it },
        )
        if (!started) fail("The connection is busy. Try again.")
    }

    private fun acceptSnapshot(text: String) {
        acceptRoot(SshSession.Event.OperationList(0, text.toByteArray(Charsets.UTF_8), ByteArray(0), 0))
    }

    private fun acceptRoot(event: SshSession.Event.OperationList) {
        lookup = null
        val route = route ?: return
        if (!current(route)) return
        val root = if (event.exitStatus == 0) runCatching {
            rootFor(route, event.stdout.toString(Charsets.UTF_8))
        }.getOrNull() else null
        if (root == null) {
            fail("Herdr did not report a working folder for this terminal.")
            return
        }
        this.root = root
        // One-shot: a later retry after a failed root lookup keeps it, since nothing was opened yet.
        val opening = intent
        intent = FilesIntent.Folder
        when (opening) {
            FilesIntent.Diff -> beginDiffAt(root, FilesListing.Unread)
            is FilesIntent.Link -> openLink(root, opening.link)
            FilesIntent.Folder -> fetch(FilesRead(emptyList()), canonical = false)
        }
    }

    private fun openLink(root: String, link: TerminalFileLink) {
        val resolved = TerminalFileLink.resolveInRoot(root, link)
        if (resolved == null) {
            fail("This file path can’t be opened.", canRetry = false)
            return
        }
        this.root = resolved.root
        folder = resolved.parts.dropLast(1)
        fetch(FilesRead(resolved.parts, autoDetect = true, initialLine = resolved.line), canonical = false)
    }

    private fun beginDiffAt(folder: String, listing: FilesListing) {
        updateOpen {
            it.copy(
                folder = folder,
                listing = listing,
                view = FilesView.Diff(AgentGitDiffUiState(folder = folder, mode = GitDiffMode.ALL)),
                notice = null,
            )
        }
        fetchDiff(folder, GitDiffMode.ALL)
    }

    private fun fetchedFolder(
        open: FilesMode.Open, path: String, listing: FilesListing, canGoBack: Boolean,
    ): FilesMode.Open = open.copy(
        folder = path, listing = listing, canGoBack = canGoBack, view = FilesView.Browsing(),
    )

    private fun fetch(target: FilesRead, canonical: Boolean = (mode as? FilesMode.Open)?.folder != null) {
        val route = route ?: return
        val root = root ?: return
        if (!current(route) || request != null) return
        lastRead = target
        downloadableFile = null
        beginLoading()
        request = ssh.readFiles(route.pty, root, target.parts, target.preview, canonical, target.autoDetect) { pending, result ->
            val image = when (result) {
                is SftpRead.Image -> decodeAgentFileImage(result.bytes)
                is SftpRead.OpenedFile -> (result.content as? SftpRead.Image)?.let { decodeAgentFileImage(it.bytes) }
                else -> null
            }
            main.post {
                if (!current(route) || request !== pending) return@post
                request = null
                val open = mode as? FilesMode.Open ?: return@post
                mode = when (result) {
                    is SftpRead.Failure -> open.copy(view = FilesView.Failed(result.message, canRetry = true))
                    is SftpRead.Folder -> {
                        this.root = result.root
                        folder = target.parts
                        fetchedFolder(open, result.path, FilesListing.Read(
                            result.entries.map {
                                AgentFileEntry(it.name, it.directory, it.directory || it.regular, it.identity)
                            },
                        ), canGoBack = target.parts.isNotEmpty())
                    }
                    is SftpRead.Preview -> {
                        downloadableFile = target
                        open.copy(view = FilesView.Viewing(
                            FilesContent.Text(AgentFilePreview(target.parts.last(), result.text, result.truncated, target.initialLine)),
                        ))
                    }
                    is SftpRead.Image -> {
                        downloadableFile = target
                        val name = target.parts.last()
                        open.copy(view = FilesView.Viewing(
                            if (image == null) FilesContent.Unrenderable(name)
                            else FilesImageContent(AgentFileImagePreview(name, image)),
                        ))
                    }
                    SftpRead.Unrenderable -> {
                        downloadableFile = target
                        open.copy(view = FilesView.Viewing(FilesContent.Unrenderable(target.parts.last())))
                    }
                    is SftpRead.OpenedFile -> {
                        // The terminal link opened a file directly: the folder listing is still unknown.
                        this.root = result.root
                        folder = target.parts.dropLast(1)
                        val file = target.copy(preview = true, autoDetect = false)
                        lastRead = file
                        downloadableFile = file
                        val name = target.parts.last()
                        val base = fetchedFolder(open, result.folder, FilesListing.Unread, canGoBack = folder.isNotEmpty())
                        when (val content = result.content) {
                            is SftpRead.Preview -> base.copy(view = FilesView.Viewing(FilesContent.Text(
                                AgentFilePreview(name, content.text, content.truncated, target.initialLine),
                            )))
                            is SftpRead.Image -> base.copy(view = FilesView.Viewing(
                                if (image == null) FilesContent.Unrenderable(name)
                                else FilesImageContent(AgentFileImagePreview(name, image)),
                            ))
                            SftpRead.Unrenderable -> base.copy(view = FilesView.Viewing(FilesContent.Unrenderable(name)))
                            is SftpRead.Failure -> {
                                downloadableFile = null
                                base.copy(view = FilesView.Failed(content.message, canRetry = true))
                            }
                            else -> base.copy(view = FilesView.Viewing(FilesContent.Unrenderable(name)))
                        }
                    }
                }
            }
        }
        if (request == null) fail("The connection is busy. Try again.")
    }

    fun openEntry(entry: AgentFileEntry) {
        val open = mode as? FilesMode.Open ?: return
        if (!mode.canAct() || downloadableFile != null || entry !in open.entries || !entry.canOpen) return
        updateOpen { it.copy(notice = null) }
        fetch(FilesRead(folder + entry.name, preview = !entry.isDirectory))
    }

    fun openDiff() {
        val open = mode as? FilesMode.Open ?: return
        val target = open.folder ?: return
        if (!mode.canAct()) return
        beginDiffAt(target, open.listing)
    }

    fun selectDiffMode(diffMode: GitDiffMode) {
        val state = ((mode as? FilesMode.Open)?.view as? FilesView.Diff)?.state ?: return
        if (state.loading || state.notARepo || state.mode == diffMode) return
        updateDiff { it.copy(mode = diffMode, loading = true, error = null) }
        fetchDiff(state.folder, diffMode)
    }

    fun retryDiff() {
        val state = ((mode as? FilesMode.Open)?.view as? FilesView.Diff)?.state ?: return
        if (state.loading) return
        if (root == null) {
            intent = FilesIntent.Diff
            resolveRoot()
            return
        }
        beginLoading()
        fetchDiff(state.folder, state.mode)
    }

    private fun cancelDiff() {
        diffLookup?.let { operations.take(it); ssh.cancelOperation(it) }
        diffLookup = null
    }

    private fun fetchDiff(folder: String, diffMode: GitDiffMode) {
        val route = route ?: return
        if (!current(route)) return
        cancelDiff()
        val command = AgentGitDiff.command(folder, diffMode)
        if (command == null) {
            fail("This folder path can’t be inspected.", canRetry = false)
            return
        }
        val id = ssh.listOnTransport(command)
        if (id == null) {
            fail("The connection is busy. Try again.")
            return
        }
        diffLookup = id
        check(operations.register(id) { result ->
            if (diffLookup != id) return@register
            diffLookup = null
            if (!current(route)) return@register
            val state = ((mode as? FilesMode.Open)?.view as? FilesView.Diff)?.state ?: return@register
            if (state.folder != folder || state.mode != diffMode) return@register
            val next = when (result) {
                is SshOperationResult.Listed ->
                    when (val parsed = AgentGitDiff.parseResponse(result.event.stdout, result.event.exitStatus, diffMode)) {
                        is GitDiffResponse.Ready -> state.copy(
                            loading = false, summary = parsed.summary, notARepo = false, error = null,
                        )
                        GitDiffResponse.NotARepo -> state.copy(
                            loading = false, summary = null, notARepo = true, error = null,
                        )
                        is GitDiffResponse.Failure -> state.copy(
                            loading = false, error = parsed.message, canRetry = parsed.canRetry,
                        )
                    }
                is SshOperationResult.Failed -> state.copy(
                    loading = false, error = "Could not load Git diff. Try again.", canRetry = true,
                )
                is SshOperationResult.Switched -> return@register
            }
            updateOpen { it.copy(view = FilesView.Diff(next)) }
        })
    }

    private fun currentDownload(download: FileDownload): Boolean =
        activeDownload === download && download.gate.canWrite && current(download.route) &&
            root == download.root && downloadableFile === download.file

    fun prepareFileSave(): Intent? {
        val open = mode as? FilesMode.Open ?: return null
        val view = open.view as? FilesView.Viewing ?: return null
        val route = route ?: return null
        val root = root ?: return null
        val selection = downloadableFile ?: return null
        val name = selection.parts.lastOrNull() ?: return null
        if (downloadPicker != null || activeDownload != null || !current(route) ||
            lastRead !== selection || !selection.preview || name != view.content.name()) return null
        val download = FileDownload(route, root, selection)
        activeDownload = download
        downloadPicker = download
        updateOpen { it.copy(view = view.copy(downloading = true, downloadMessage = null)) }
        val extension = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        return Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime).putExtra(Intent.EXTRA_TITLE, name)
    }

    fun fileSavePickerFailed() {
        val download = downloadPicker ?: return
        downloadPicker = null
        endDownload(download, "Could not open Android’s save picker.", removeTarget = false)
    }

    fun savePicked(uri: Uri?) {
        val download = downloadPicker ?: return
        downloadPicker = null
        download.target = uri?.takeIf { it.scheme == "content" }
        if (!currentDownload(download)) {
            endDownload(download, null)
            return
        }
        if (download.target == null) {
            endDownload(download, if (uri == null) null else "Android did not return a writable document.", removeTarget = false)
            return
        }
        val stage = runCatching { File.createTempFile("herdr-export-", ".tmp", app.cacheDir) }.getOrNull()
        if (stage == null) {
            endDownload(download, "Could not prepare the download.")
            return
        }
        download.stage = stage
        download.request = ssh.downloadFile(download.route.pty, download.root, download.file.parts, stage) { pending, result ->
            main.post {
                if (!currentDownload(download) || download.request !== pending) {
                    stage.delete()
                    endDownload(download, null)
                    return@post
                }
                download.request = null
                when (result) {
                    is SftpDownload.Failure -> endDownload(download, result.message)
                    is SftpDownload.Success -> saveStagedDownload(download, stage, result.bytes)
                }
            }
        }
        if (download.request == null) endDownload(download, "The connection is busy. Try again.")
    }

    private fun saveStagedDownload(download: FileDownload, stage: File, bytes: Long) {
        val target = download.target ?: return endDownload(download, "Android did not return a writable document.")
        download.copying = true
        Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable {
            fun checkRoute() {
                if (!download.gate.canWrite || !ssh.isFilesIdentity(download.route.pty)) throw IOException("Download canceled")
            }
            var failure: String? = null
            try {
                checkRoute()
                if (stage.length() != bytes) throw IOException("Incomplete staged file")
                stage.inputStream().use { input ->
                    val output = resolver.openOutputStream(target, "wt") ?: throw IOException("Document cannot be opened")
                    output.use {
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        while (true) {
                            checkRoute()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            copied += count
                        }
                        if (copied != bytes) throw IOException("Incomplete save")
                        output.flush()
                    }
                }
                checkRoute()
                if (!download.gate.commit()) throw IOException("Download canceled")
            } catch (_: Exception) {
                failure = "Could not save the download."
            } finally {
                stage.delete()
                // Do not tie this worker to ViewModel coroutine cancellation: it
                // must close and clean up a provider already opened by the save.
                main.post {
                    download.copying = false
                    endDownload(download, failure ?: "File saved.", removeTarget = !download.gate.committed)
                }
            }
        })
    }

    private fun endDownload(download: FileDownload, message: String?, removeTarget: Boolean = true) {
        val wasCurrent = activeDownload === download
        if (wasCurrent) {
            activeDownload = null
            updateOpen { open ->
                val view = open.view as? FilesView.Viewing ?: return@updateOpen open
                open.copy(view = view.copy(downloading = false, downloadMessage = message))
            }
        }
        if (!download.gate.committed) download.gate.cancel()
        download.request?.let(ssh::cancelFiles)
        download.request = null
        if (download.copying) return // The writer closes the document before cleanup.
        download.stage?.delete()
        download.stage = null
        val target = download.target?.takeIf { removeTarget && !download.gate.committed }
        if (target != null && !download.cleanupStarted) {
            download.cleanupStarted = true
            // ACTION_CREATE_DOCUMENT returns a new document, never an existing file to overwrite.
            // A provider may refuse deletion; make that limitation visible in the current preview.
            Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable {
                val removed = runCatching {
                    DocumentsContract.isDocumentUri(app, target) &&
                        DocumentsContract.deleteDocument(resolver, target)
                }.getOrDefault(false)
                if (!removed && wasCurrent && message != null) main.post {
                    val open = mode as? FilesMode.Open ?: return@post
                    val view = open.view as? FilesView.Viewing ?: return@post
                    if (current(download.route) && downloadableFile === download.file && view.downloadMessage == message)
                        updateOpen { it.copy(view = view.copy(downloadMessage = "$message The destination may contain an incomplete file.")) }
                }
            })
        }
    }

    private fun currentUpload(upload: FileUpload): Boolean =
        activeUpload === upload && current(upload.route) &&
            upload.anchor.matches(root, folder, (mode as? FilesMode.Open)?.folder)

    private fun prepareFileUpload(): Boolean {
        val open = mode as? FilesMode.Open ?: return false
        val route = route ?: return false
        val root = root ?: return false
        val folder = open.folder ?: return false
        if (uploadPicker != null || activeUpload != null || activeDownload != null || !current(route) ||
            request != null || !mode.canAct() || downloadableFile != null) return false
        val upload = FileUpload(route, FilesUploadAnchor(root, this.folder.toList(), folder))
        activeUpload = upload
        uploadPicker = upload
        updateOpen { it.copy(view = FilesView.Browsing(transfer = FilesTransfer.UPLOAD), notice = null) }
        return true
    }

    fun startProtectedFileUpload(activity: ComponentActivity, launchPicker: () -> Unit) {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !prepareFileUpload()) return
        val upload = checkNotNull(activeUpload)
        upload.foregroundLease = UploadForegroundService.start(activity, onReady = {
            if (!currentUpload(upload) || activity.isFinishing || activity.isDestroyed ||
                !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                endUpload(upload, null)
            } else {
                upload.pickerLaunched = true
                runCatching { launchPicker() }.onFailure {
                    upload.pickerLaunched = false
                    endUpload(upload, "Could not open Android’s file picker.")
                }
            }
        }, onFailure = {
            if (currentUpload(upload)) endUpload(upload, when {
                upload.request != null -> "Upload protection stopped. Reopen this folder to check whether the file was saved."
                upload.pickerLaunched -> "Upload protection stopped before the file was sent. Try again."
                else -> "Android could not keep Pocket connected for the file picker. Try again."
            }) else endUpload(upload, null)
        })
        if (upload.foregroundLease == null)
            endUpload(upload, "Android could not keep Pocket connected for the file picker. Try again.")
    }

    fun uploadPicked(uri: Uri?) {
        val upload = uploadPicker ?: run {
            // Android can restore the picker result after killing Pocket's process.
            // The old route/authorization isn't restorable: never send to a fresh connection.
            FilesUploadInterruption.onPickerWithoutRoute(uri != null)?.let { notice = it }
            return
        }
        uploadPicker = null
        if (!currentUpload(upload) || uri == null) {
            endUpload(upload, null)
            return
        }
        if (upload.foregroundLease?.let(UploadForegroundService::isValid) != true) {
            endUpload(upload, "Upload protection expired before the file was sent. Try again.")
            return
        }
        if (uri.scheme != "content") {
            endUpload(upload, "Android did not return a readable document.")
            return
        }
        scope.launch {
            val name = withContext(Dispatchers.IO) {
                runCatching {
                    val display = android.provider.OpenableColumns.DISPLAY_NAME
                    resolver.query(uri, arrayOf(display), null, null, null)?.use { cursor ->
                        val index = cursor.getColumnIndex(display)
                        if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
                    }
                }.getOrNull()
            }
            if (!currentUpload(upload)) {
                endUpload(upload, null)
                return@launch
            }
            if (upload.foregroundLease?.let(UploadForegroundService::isValid) != true) {
                endUpload(upload, "Upload protection expired before the file was sent. Try again.")
                return@launch
            }
            if (name == null || !AgentFiles.entryName(name)) {
                endUpload(upload, "This document does not have a usable file name.")
                return@launch
            }
            upload.request = ssh.uploadFile(upload.route.pty, upload.anchor.root, upload.anchor.parts, name,
                source = { resolver.openInputStream(uri) ?: throw FileNotFoundException("Unreadable document") }) { pending, result ->
                main.post {
                    if (!currentUpload(upload) || upload.request !== pending) return@post
                    upload.request = null
                    when (result) {
                        is SftpUpload.Failure -> endUpload(upload, result.message)
                        is SftpUpload.Success -> {
                            endUpload(upload, "File uploaded.")
                            fetch(FilesRead(upload.anchor.parts))
                        }
                    }
                }
            }
            if (upload.request == null) endUpload(upload, "The connection is busy. Try again.")
        }
    }

    private fun endUpload(upload: FileUpload, message: String?) {
        if (uploadPicker === upload && !upload.pickerLaunched) uploadPicker = null
        upload.foregroundLease?.let { UploadForegroundService.release(app, it) }
        upload.foregroundLease = null
        if (activeUpload === upload) {
            activeUpload = null
            updateOpen { open ->
                val view = open.view as? FilesView.Browsing ?: return@updateOpen open
                open.copy(view = view.copy(transfer = null), notice = message)
            }
        }
        upload.request?.let(ssh::cancelFiles)
        upload.request = null
    }

    fun askDeleteEntry(entry: AgentFileEntry) {
        val open = mode as? FilesMode.Open ?: return
        val route = route ?: return
        val root = root ?: return
        val folder = open.folder ?: return
        if (!mode.canAct() || downloadableFile != null || entry !in open.entries || !entry.canOpen) return
        val prompt = AgentFileDeletePrompt(entry.name, folder, entry.isDirectory)
        pendingDelete = FilesDelete(route, FilesUploadAnchor(root, this.folder.toList(), folder), entry, prompt)
        updateOpen { it.copy(view = FilesView.Browsing(prompt = FilesPrompt.Delete(prompt)), notice = null) }
    }

    fun cancelDelete(prompt: AgentFileDeletePrompt) {
        if (pendingDelete?.prompt !== prompt || deleteRequest != null) return
        pendingDelete = null
        updateOpen { open ->
            val view = open.view as? FilesView.Browsing ?: return@updateOpen open
            open.copy(view = view.copy(prompt = null))
        }
    }

    fun confirmDelete(prompt: AgentFileDeletePrompt) {
        val target = pendingDelete ?: return
        val open = mode as? FilesMode.Open ?: return
        val view = open.view as? FilesView.Browsing ?: return
        if (target.prompt !== prompt || deleteRequest != null) return
        if (!current(target.route) || !target.anchor.matches(root, folder, open.folder) ||
            downloadableFile != null || target.entry !in open.entries) {
            cancelDelete(prompt)
            return
        }
        updateOpen { it.copy(view = FilesView.Browsing(transfer = FilesTransfer.DELETE), notice = null) }
        deleteRequest = ssh.deleteFile(target.route.pty, target.anchor.root, target.anchor.parts, target.entry.name,
            expected = target.entry.identity, directory = target.entry.isDirectory) { pending, result ->
            main.post {
                if (deleteRequest !== pending || pendingDelete !== target || !current(target.route) ||
                    !target.anchor.matches(root, folder, (mode as? FilesMode.Open)?.folder)) return@post
                deleteRequest = null
                pendingDelete = null
                when (result) {
                    SftpDelete.Success -> {
                        updateOpen {
                            it.copy(
                                view = FilesView.Browsing(),
                                notice = if (target.entry.isDirectory) "Folder deleted." else "File deleted.",
                            )
                        }
                        fetch(FilesRead(target.anchor.parts))
                    }
                    is SftpDelete.Failure -> updateOpen {
                        it.copy(view = FilesView.Browsing(), notice = result.message)
                    }
                }
            }
        }
        if (deleteRequest == null) {
            pendingDelete = null
            updateOpen { it.copy(view = FilesView.Browsing(), notice = "Could not start the deletion. Try again.") }
        }
    }

    fun askNewFolder() {
        val open = mode as? FilesMode.Open ?: return
        val route = route ?: return
        val root = root ?: return
        val folder = open.folder ?: return
        if (!mode.canAct() || downloadableFile != null) return
        val prompt = AgentNewFolderPrompt(folder)
        pendingMkdir = FilesMkdir(route, FilesUploadAnchor(root, this.folder.toList(), folder), prompt)
        updateOpen { it.copy(view = FilesView.Browsing(prompt = FilesPrompt.NewFolder(prompt)), notice = null) }
    }

    fun cancelNewFolder(prompt: AgentNewFolderPrompt) {
        if (pendingMkdir?.prompt !== prompt || mkdirRequest != null) return
        pendingMkdir = null
        updateOpen { open ->
            val view = open.view as? FilesView.Browsing ?: return@updateOpen open
            open.copy(view = view.copy(prompt = null))
        }
    }

    fun confirmNewFolder(prompt: AgentNewFolderPrompt, name: String) {
        val target = pendingMkdir ?: return
        val open = mode as? FilesMode.Open ?: return
        if (target.prompt !== prompt || mkdirRequest != null || !AgentFiles.newFolderName(name)) return
        if (open.view !is FilesView.Browsing || !current(target.route) ||
            !target.anchor.matches(root, folder, open.folder) || downloadableFile != null) {
            cancelNewFolder(prompt)
            return
        }
        updateOpen { it.copy(view = FilesView.Browsing(transfer = FilesTransfer.MKDIR), notice = null) }
        mkdirRequest = ssh.createFolder(target.route.pty, target.anchor.root, target.anchor.parts, name) { pending, result ->
            main.post {
                if (mkdirRequest !== pending || pendingMkdir !== target || !current(target.route) ||
                    !target.anchor.matches(root, folder, (mode as? FilesMode.Open)?.folder)) return@post
                mkdirRequest = null
                pendingMkdir = null
                when (result) {
                    SftpMkdir.Success -> {
                        updateOpen { it.copy(view = FilesView.Browsing(), notice = "Folder created.") }
                        fetch(FilesRead(target.anchor.parts))
                    }
                    is SftpMkdir.Failure -> updateOpen {
                        it.copy(view = FilesView.Browsing(), notice = result.message)
                    }
                }
            }
        }
        if (mkdirRequest == null) {
            pendingMkdir = null
            updateOpen { it.copy(view = FilesView.Browsing(), notice = "Could not create the folder. Try again.") }
        }
    }

    fun retry() {
        val open = mode as? FilesMode.Open ?: return
        if (open.view is FilesView.Loading || route == null) return
        if (open.view is FilesView.Diff) {
            retryDiff()
            return
        }
        if (root == null) {
            resolveRoot()
            return
        }
        // An unread listing is retried as a folder; lastRead may point at a link's file.
        fetch(if (open.listingUnread) FilesRead(folder) else lastRead)
    }

    fun back() {
        if (deleteRequest != null || mkdirRequest != null) return
        pendingMkdir?.let { cancelNewFolder(it.prompt); return }
        pendingDelete?.let { cancelDelete(it.prompt); return }
        activeUpload?.let {
            val transferring = it.request != null
            endUpload(it, if (transferring) "Upload interrupted. Reopen this folder to check whether it finished." else null)
            return
        }
        activeDownload?.let { endDownload(it, null) }
        val open = mode as? FilesMode.Open ?: return
        val view = open.view
        if (view is FilesView.Diff) {
            // Opened straight from the agent menu: no folder listing to return to.
            if (open.listing !is FilesListing.Read) close()
            else {
                cancelDiff()
                updateOpen { it.copy(view = FilesView.Browsing()) }
            }
            return
        }
        when (open.backAction()) {
            FilesBackAction.MENU -> close()
            FilesBackAction.CANCEL_READ -> {
                request?.let(ssh::cancelFiles)
                request = null
                updateOpen { it.cancelledRead() }
            }
            FilesBackAction.FOLDER_CONTENTS -> {
                downloadableFile = null
                updateOpen { it.copy(view = FilesView.Browsing()) }
                if (open.listing !is FilesListing.Read && root != null) fetch(FilesRead(folder))
            }
            FilesBackAction.PARENT -> {
                updateOpen { it.copy(view = FilesView.Browsing(), notice = null) }
                fetch(FilesRead(folder.dropLast(1)))
            }
        }
    }

    fun close() {
        cancelDiff()
        mkdirRequest?.let(ssh::cancelFiles)
        mkdirRequest = null
        pendingMkdir = null
        deleteRequest?.let(ssh::cancelFiles)
        deleteRequest = null
        pendingDelete = null
        activeUpload?.let { endUpload(it, null) }
        activeDownload?.let { endDownload(it, null) }
        lookup?.let { operations.take(it); ssh.cancelOperation(it) }
        request?.let(ssh::cancelFiles)
        request = null
        lookup = null
        mode = FilesMode.Closed
        route = null
        intent = FilesIntent.Folder
        root = null
        folder = emptyList()
        lastRead = FilesRead(emptyList())
        downloadableFile = null
    }

    private fun FilesContent.name(): String? = when (this) {
        is FilesContent.Text -> preview.name
        is FilesContent.Unrenderable -> name
        is FilesImageContent -> preview.name
    }
}

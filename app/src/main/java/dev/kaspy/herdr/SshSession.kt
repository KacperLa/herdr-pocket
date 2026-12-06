package dev.kaspy.herdr

import com.jcraft.jsch.ChannelDirectStreamLocal
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One SSH transport and active PTY, plus at most one listing or pending replacement. All events run on a worker; consumers
 * dispatch to their UI thread and call [isCurrent] there before applying the event.
 */
class SshSession(private val onEvent: (Long, Event) -> Unit) : AutoCloseable {
    sealed interface Event {
        data object Connected : Event
        data object TransportReady : Event
        data class Output(val bytes: ByteArray) : Event
        data class ErrorOutput(val bytes: ByteArray) : Event
        data class RejectedHostKey(val actual: String, val expected: String?) : Event
        data class Closed(val exitStatus: Int?) : Event
        /** A managed PTY ended; the pinned host transport is still authenticated. */
        data class TerminalEnded(val channel: Any, val exitStatus: Int?) : Event
        /** An established PTY lost its SSH transport before an exit status arrived. */
        data object TransportLost : Event
        data class Failed(val message: String) : Event
        data class OperationList(val id: Long, val stdout: ByteArray, val stderr: ByteArray, val exitStatus: Int?) : Event
        data class OperationSwitched(val id: Long) : Event
        data class OperationFailed(val id: Long, val message: String, val tooLarge: Boolean = false, val rejectedJumpPin:String?=null) : Event
    }

    private class JumpCredentials(val config:SshConfig,val key:ByteArray?,val passphrase:ByteArray?) {
        fun clear() {key?.fill(0);passphrase?.fill(0)}
    }

    private data class Size(val columns: Int, val rows: Int, val px: Int, val py: Int)

    private class Operation(
        val id: Long, val switchSize: Size?, val tui:Boolean,
        val deadlineMs: Long,
    ) {
        @Volatile var canceled = false
        @Volatile var overflow = false
        @Volatile var jumpProxy:SshJumpProxy? = null
        private val tuiFrame = if(tui) TuiAttachFrame() else null
        @Volatile var frameReady = false
            private set
        fun observeOutput(bytes:ByteArray,offset:Int,count:Int) {
            if(!frameReady && tuiFrame?.observe(bytes,offset,count)==true) frameReady=true
        }
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val pending = mutableListOf<Event>()
        var pendingBytes = 0
    }

    private class Attempt(
        val generation: Long, val initialSize: Size, @Volatile var pty: Boolean,
        val transportOnly: Boolean, val keepHost: Boolean,
    ) {
        @Volatile var socket: Socket? = null
        @Volatile var channel: ChannelExec? = null
        @Volatile var session: com.jcraft.jsch.Session? = null
        var paneSession:com.jcraft.jsch.Session? = null // guarded by lock
        val outputOrder = Any()
        var switchOperation: Operation? = null  // guarded by the transport lock
        val listOperations = LinkedHashMap<Long, Operation>()  // guarded by the transport lock
        var ending = false               // guarded by the transport lock
        @Volatile var input: OutputStream? = null
        @Volatile var desiredSize: Size = initialSize
        @Volatile var setupComplete = false
        @Volatile var timedOut = false
        @Volatile var commandTimedOut = false
        @Volatile var outputExceeded = false
        @Volatile var transportReadFailed = false
        // The JSch reader is the only writer of these counts.
        var stdoutBytes = 0
        var stderrBytes = 0
    }

    private val lock = Any()
    private val reader = Executors.newSingleThreadExecutor { r -> Thread(r, "herdr-ssh").apply { isDaemon = true } }
    private val operations = Executors.newFixedThreadPool(MAX_LIST_OPERATIONS + 1) { r ->
        Thread(r, "herdr-ssh-operation").apply { isDaemon = true }
    }
    private val filesWorker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1)) { r ->
        Thread(r, "herdr-sftp").apply { isDaemon = true }
    }
    private val deadline = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "herdr-ssh-deadline").apply { isDaemon = true }
    }
    private val writer = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(64)) { r ->
        Thread(r, "herdr-ssh-input").apply { isDaemon = true }
    }
    private var generation = 0L
    private var active: Attempt? = null
    private var nextOperation = 0L
    private var permanentlyClosed = false

    /**
     * With no pin this only obtains the remote fingerprint and rejects the host.
     * No private key is parsed or offered for this discovery. Caller retains
     * ownership of its credential arrays and can clear them once this returns.
     */
    internal fun connect(
        config: SshConfig,
        privateKey: ByteArray,
        passphrase: ByteArray?,
        command: RemoteCommand,
        columns: Int = 80,
        rows: Int = 24,
        pty: Boolean = true,
        transportOnly: Boolean = false,
        keepTransportOnPtyClose: Boolean = false,
    ): Long? {
        val endpoint = config.copy(
            host = config.host.trim().removeSurrounding("[", "]"),
            user = config.user.trim(),
            expectedPin = config.expectedPin?.trim()?.ifEmpty { null }
        )
        require(endpoint.host.isNotEmpty() && endpoint.host.none { it.isWhitespace() || it.isISOControl() }) {
            "Enter an SSH host name or address."
        }
        require(endpoint.user.isNotEmpty() && endpoint.user.none { it.isISOControl() }) { "Enter an SSH username." }
        require(endpoint.port in 1..65535) { "SSH port must be between 1 and 65535." }
        require(endpoint.expectedPin == null || isSshSha256Pin(endpoint.expectedPin)) {
            "Enter the verified SHA256: fingerprint shown by OpenSSH."
        }
        require(command.command.isNotBlank() && '\u0000' !in command.command) { "An attach command is required." }
        require(!keepTransportOnPtyClose || (pty && endpoint.expectedPin != null))
        require(!transportOnly || (!pty && endpoint.expectedPin != null)) { "An idle transport requires a pinned host and no PTY." }
        if (endpoint.expectedPin != null) {
            require(privateKey.size in 1..MAX_KEY_BYTES) { "Choose an SSH private key file (up to 128 KiB)." }
            require((passphrase?.size ?: 0) <= MAX_KEY_BYTES) { "The passphrase is too long." }
        }

        return synchronized(lock) {
            if (permanentlyClosed || active != null) return@synchronized null
            val attempt = Attempt(++generation, size(columns, rows, 0, 0), pty, transportOnly, transportOnly || keepTransportOnPtyClose)
            val keyCopy = if (endpoint.expectedPin != null) privateKey.copyOf() else null
            val passCopy = if (keyCopy != null) passphrase?.copyOf() else null
            active = attempt
            reader.execute { runAttempt(attempt, endpoint, keyCopy, passCopy, command) }
            attempt.generation
        }
    }

    fun isCurrent(id: Long): Boolean = synchronized(lock) { !permanentlyClosed && generation == id }

    fun hasIdleTransport(): Boolean = synchronized(lock) {
        active?.let { it.keepHost && it.setupComplete && !it.ending && it.channel == null && it.session?.isConnected == true } == true
    }

    /** Opaque channel identity, not SSH transport generation: switching agents replaces it. */
    fun terminalIdentity(): Any? = synchronized(lock) {
        active?.takeIf { it.pty && it.setupComplete && !it.ending && it.input!=null }
            ?.channel?.takeIf { it.isConnected }
    }

    internal fun transportIdentity(): Any? = synchronized(lock) {
        active?.takeIf {it.setupComplete && !it.ending && it.session?.isConnected==true}
    }

    internal fun isFilesIdentity(identity:Any):Boolean = synchronized(lock) {
        active?.let {it.setupComplete && !it.ending && it.session?.isConnected==true &&
            (it===identity || it.channel===identity)}==true
    }

    private fun liveLucidAttempt():Attempt? = synchronized(lock) {
        active?.takeIf {it.setupComplete && !it.ending && it.session?.isConnected==true}
    }

    /** Captures the pinned transport and an exact socket already associated with a Herdr pane. */
    internal fun lucidTunnel(endpoint:LucidAdvertisement): (()->LucidTunnel)? {
        if(!lucidPaneId.matches(endpoint.paneId) || !endpoint.socketPath.contains("/.lucid-pocket/")) return null
        val attempt=liveLucidAttempt() ?: return null
        return {openLucidSocket(attempt,endpoint.socketPath,3000,graceful=true)}
    }

    private fun openLucidSocket(attempt:Attempt,path:String,connectMs:Int,graceful:Boolean):LucidTunnel {
        val channel=synchronized(lock) {
            val session=attempt.session ?: throw IOException("SSH transport closed")
            check(active===attempt && !attempt.ending && session.isConnected) {"SSH transport changed"}
            session.openChannel("direct-streamlocal@openssh.com") as ChannelDirectStreamLocal
        }
        try {
            channel.socketPath=path
            val input=channel.inputStream
            val output=channel.outputStream
            channel.connect(connectMs)
            check(liveLucidAttempt()===attempt && channel.isConnected) {"Lucid socket is not connected"}
            return LucidTunnel(input,output) {
                if(!graceful) channel.disconnect()
                else runCatching {deadline.execute {
                    runCatching {output.close()}
                    runCatching {deadline.schedule({channel.disconnect()},500,TimeUnit.MILLISECONDS)}
                        .onFailure {channel.disconnect()}
                }}.onFailure {channel.disconnect()}
            }
        } catch(error:Exception) {
            channel.disconnect()
            throw error
        }
    }

    internal suspend fun lucidList(transport:Any):LucidDiscovery {
        val attempt=liveLucidAttempt()?.takeIf {it===transport} ?: return LucidDiscovery.Unavailable
        return try {
            val paths=withContext(Dispatchers.IO) {lucidSocketCandidates(attempt)}
            val indexed=paths.mapNotNull {path -> lucidIndexedSocketKey(path)?.let {it to path}}
                .groupBy({it.first},{it.second})
            LucidDiscovery.Complete(indexed=indexed)
        } catch(error:CancellationException) {
            throw error
        } catch(_:Exception) {
            LucidDiscovery.Unavailable
        }
    }

    internal suspend fun verifyLucidSocket(
        transport:Any,path:String,session:String?,paneId:String,
    ):LucidPaneResolution = withContext(Dispatchers.IO) {
        val attempt=liveLucidAttempt()?.takeIf {it===transport} ?: return@withContext LucidPaneResolution.Retry
        if(lucidIndexedSocketKey(path)!=lucidPaneIndex(session,paneId)) return@withContext LucidPaneResolution.Retry
        val match=runCatching {describeLucidSocket(attempt,path)}.getOrNull()
            ?.takeIf {it.paneId==paneId && it.herdrSession==(session ?: "default") && liveLucidAttempt()===attempt}
        match?.let(LucidPaneResolution::Chat) ?: LucidPaneResolution.Retry
    }

    private fun describeLucidSocket(attempt:Attempt,path:String):LucidAdvertisement =
        openLucidSocket(attempt,path,750,graceful=false).use {socket ->
            val timeout=deadline.schedule({socket.close()},900,TimeUnit.MILLISECONDS)
            try {
                socket.output.write("{\"op\":\"describe\",\"version\":1}\n".toByteArray(Charsets.UTF_8))
                socket.output.flush()
                val row=readLucidRecord(socket.input,LUCID_DESCRIPTION_MAX_BYTES)
                checkNotNull(row?.let {parseLucidDescription(it,path)}) {"Invalid Lucid description"}
            } finally {timeout.cancel(false)}
        }

    private fun lucidSocketCandidates(attempt:Attempt):List<String> {
        val sftp=synchronized(lock) {
            check(liveLucidAttempt()===attempt)
            attempt.session?.openChannel("sftp") as ChannelSftp
        }
        try {
            sftp.connect(2000)
            val timeout=deadline.schedule({sftp.disconnect()},2000,TimeUnit.MILLISECONDS)
            try {
                val home=sftp.home
                val dir=checkNotNull(lucidRegistryDir(home))
                val info=try {sftp.lstat(dir)} catch(error:SftpException) {
                    if(error.id==ChannelSftp.SSH_FX_NO_SUCH_FILE) return emptyList()
                    throw error
                }
                check(info.isDir && !info.isLink && (info.permissions and 511)==448) // 0700
                var entries=0
                val candidates=mutableListOf<String>()
                sftp.ls(dir) { item ->
                    entries++
                    val attrs=item.attrs
                    if(attrs.isSock && !attrs.isLink && attrs.getUId()==info.getUId() && (attrs.permissions and 511)==384) { // 0600
                        lucidSocketPath(home,item.filename)?.let(candidates::add)
                    }
                    if(entries>1024 || candidates.size>128) ChannelSftp.LsEntrySelector.BREAK else ChannelSftp.LsEntrySelector.CONTINUE
                }
                check(entries<=1024 && candidates.size<=128)
                return candidates.sorted()
            } finally {timeout.cancel(false)}
        } finally {sftp.disconnect()}
    }

    fun send(bytes: ByteArray): Boolean = enqueueInput(null, bytes)

    fun sendToTerminal(identity: Any, bytes: ByteArray): Boolean = enqueueInput(identity, bytes)

    private fun enqueueInput(identity: Any?, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_INPUT_BYTES) return false
        val (attempt, stream) = synchronized(lock) {
            val current=active ?: return false
            if(identity!=null && (current.channel!==identity || !current.pty || current.ending ||
                current.channel?.isConnected!=true)) return false
            current to (current.input ?: return false)
        }
        val copy = bytes.copyOf()
        return try {
            writer.execute {
                if (isActive(attempt) && attempt.input === stream) {
                    try {
                        stream.write(copy)
                        stream.flush()
                    } catch (_: IOException) {
                        // Closing the transport wakes the reader and ends this generation.
                        if (attempt.input === stream) attempt.socket?.let(::closeSocket)
                    } finally {
                        copy.fill(0)
                    }
                } else {
                    copy.fill(0)
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            copy.fill(0)
            false
        }
    }

    fun resize(columns: Int, rows: Int, widthPixels: Int = 0, heightPixels: Int = 0) {
        val attempt = synchronized(lock) { active } ?: return
        if (!attempt.pty) return
        attempt.desiredSize = size(columns, rows, widthPixels, heightPixels)
        if (attempt.input != null) resizePending(attempt)
    }

    private fun resizePending(attempt: Attempt) {
        try {
            writer.execute { if (isActive(attempt)) attempt.channel?.let { applySize(it, attempt.desiredSize) } }
        } catch (_: RejectedExecutionException) {
            // Input is bounded; retain the desired size for the next update.
        }
    }

    internal class FileRequest(private val onCancel: () -> Unit = {}) {
        @Volatile private var channel: ChannelSftp? = null
        @Volatile var canceled = false
            private set

        @Synchronized fun bind(opened: ChannelSftp): Boolean {
            if (canceled) return false
            channel = opened
            return true
        }

        @Synchronized fun markCanceled(): ChannelSftp? {
            if (!canceled) {
                canceled = true
                onCancel()
            }
            return channel
        }
    }

    internal fun cancelFiles(request: FileRequest) {
        val channel = request.markCanceled() ?: return
        try { deadline.execute { runCatching { channel.disconnect() } } }
        catch (_: RejectedExecutionException) { /* Transport shutdown closes the channel. */ }
    }

    internal fun readFiles(
        pty: Any, root: String, parts: List<String>, preview: Boolean, canonical: Boolean,
        autoDetect: Boolean = false,
        onResult: (FileRequest, SftpRead) -> Unit,
    ): FileRequest? {
        val attempt = synchronized(lock) {
            active?.takeIf { it.setupComplete && !it.ending && (it.channel===pty || it===pty) && it.session?.isConnected == true }
        } ?: return null
        val request = FileRequest()
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        fun current() = synchronized(lock) { active === attempt && !attempt.ending && (attempt.channel===pty || attempt===pty) }
        return try {
            val timeout = deadline.schedule({
                if (finished.compareAndSet(false, true)) {
                    if (!request.canceled && current()) onResult(request, SftpRead.Failure("SFTP did not respond. Try again."))
                    request.markCanceled()?.disconnect()
                }
            }, 15, TimeUnit.SECONDS)
            try {
                filesWorker.execute {
                    var channel: ChannelSftp? = null
                    var connected = false
                    val result = try {
                        if (request.canceled || !current()) return@execute
                        channel = attempt.session?.openChannel("sftp") as? ChannelSftp ?: throw IOException()
                        if (!request.bind(channel)) return@execute
                        channel.connect(5000)
                        connected = true
                        if (request.canceled || !current()) return@execute
                        if (autoDetect) AgentSftp(channel).openTarget(root, parts, canonical)
                        else AgentSftp(channel).read(root, parts, preview, canonical)
                    } catch (error: Exception) {
                        if (connected) AgentSftp.failure(error)
                        else SftpRead.Failure("This SSH connection could not open an SFTP channel.")
                    } finally {
                        timeout.cancel(false)
                        runCatching { channel?.disconnect() }
                    }
                    if (finished.compareAndSet(false, true) && !request.canceled && current()) onResult(request, result)
                }
            } catch (error: RejectedExecutionException) {
                timeout.cancel(false)
                throw error
            }
            request
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    /** Takes ownership of a unique app-private staging file until a successful callback transfers it back. */
    internal fun downloadFile(
        pty: Any, root: String, parts: List<String>, destination: File,
        onResult: (FileRequest, SftpDownload) -> Unit,
    ): FileRequest? {
        val attempt = synchronized(lock) {
            active?.takeIf { it.setupComplete && !it.ending && (it.channel===pty || it===pty) && it.session?.isConnected == true }
        } ?: return null
        val path = parts.toList()
        val request = FileRequest { destination.delete() }
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        fun current() = synchronized(lock) { active === attempt && !attempt.ending && (attempt.channel===pty || attempt===pty) }
        return try {
            val timeout = deadline.schedule({
                if (finished.compareAndSet(false, true)) {
                    val report = !request.canceled && current()
                    runCatching { request.markCanceled()?.disconnect() }
                    if (report && current()) onResult(request, SftpDownload.Failure("SFTP did not respond in time. Try again."))
                }
            }, 120, TimeUnit.SECONDS)
            try {
                filesWorker.execute {
                    var channel: ChannelSftp? = null
                    var connected = false
                    var handedOff = false
                    try {
                        if (request.canceled || !current()) return@execute
                        val result = try {
                            channel = attempt.session?.openChannel("sftp") as? ChannelSftp ?: throw IOException()
                            if (!request.bind(channel)) return@execute
                            channel.connect(5000)
                            connected = true
                            if (request.canceled || !current()) return@execute
                            AgentSftp(channel).download(root, path, destination) { !request.canceled && current() }
                        } catch (error: Exception) {
                            SftpDownload.Failure(if (connected) AgentSftp.failure(error).message
                                else "This SSH connection could not open an SFTP channel.")
                        }
                        if (finished.compareAndSet(false, true) && !request.canceled && current()) {
                            handedOff = result is SftpDownload.Success
                            if (!handedOff) destination.delete()
                            onResult(request,result)
                        }
                    } finally {
                        timeout.cancel(false)
                        runCatching { channel?.disconnect() }
                        if (!handedOff) destination.delete()
                    }
                }
            } catch (error: RejectedExecutionException) {
                timeout.cancel(false)
                throw error
            }
            request
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    internal fun uploadFile(
        pty:Any, root:String, folderParts:List<String>, name:String, source:()->InputStream,
        onResult:(FileRequest,SftpUpload)->Unit,
    ):FileRequest? {
        if(!AgentFiles.entryName(name)) return null
        val attempt=synchronized(lock) {
            active?.takeIf {it.setupComplete && !it.ending && (it.channel===pty || it===pty) && it.session?.isConnected==true}
        } ?: return null
        val path=folderParts.toList()
        val request=FileRequest()
        val reported=java.util.concurrent.atomic.AtomicBoolean()
        fun current()=synchronized(lock) {active===attempt && !attempt.ending && (attempt.channel===pty || attempt===pty)}
        return try {
            val timeout=deadline.schedule({
                if(!request.canceled && reported.compareAndSet(false,true)) {
                    runCatching { request.markCanceled()?.disconnect() }
                    if(current()) onResult(request,SftpUpload.Failure("Upload timed out. Refresh the folder before retrying."))
                }
            },120,TimeUnit.SECONDS)
            try {
                filesWorker.execute {
                    var channel:ChannelSftp?=null
                    var stage:SftpUploadStage?=null
                    try {
                        if(request.canceled || !current()) return@execute
                        var result=try {
                            channel=attempt.session?.openChannel("sftp") as? ChannelSftp ?: throw IOException()
                            if(!request.bind(channel)) return@execute
                            channel.connect(5000)
                            AgentSftp(channel).upload(root,path,name,source,
                                { !request.canceled && current() },{ stage=it })
                        } catch(error:Exception) {
                            val message=if(error is SftpException && error.id==ChannelSftp.SSH_FX_PERMISSION_DENIED)
                                "You don’t have permission to upload to this folder."
                            else "Could not upload this file over SFTP."
                            SftpUpload.Failure(message)
                        }
                        stage?.let { owned ->
                            val cleaned=channel?.takeIf {it.isConnected && !request.canceled}
                                ?.let {AgentSftp(it).cleanupUpload(owned)}==true
                            if(!cleaned) {
                                runCatching {channel?.disconnect()}
                                val cleanedAfter=cleanupUploadStage(attempt.session,owned)
                                if(!cleanedAfter && result is SftpUpload.Failure)
                                    result=SftpUpload.Failure("Upload failed; a hidden temporary folder may remain on the host.")
                            }
                        }
                        if(current() && !request.canceled && reported.compareAndSet(false,true))
                            onResult(request,result)
                    } finally {
                        timeout.cancel(false)
                        runCatching {channel?.disconnect()}
                    }
                }
            } catch(error:RejectedExecutionException) {
                timeout.cancel(false)
                throw error
            }
            request
        } catch(_:RejectedExecutionException) {null}
    }

    private fun cleanupUploadStage(session:com.jcraft.jsch.Session?,stage:SftpUploadStage):Boolean {
        if(session?.isConnected!=true) return false
        val channel=runCatching {session.openChannel("sftp") as ChannelSftp}.getOrNull() ?: return false
        val timeout=runCatching {deadline.schedule({runCatching {channel.disconnect()}},10,TimeUnit.SECONDS)}.getOrNull()
        if(timeout==null) {channel.disconnect();return false}
        return try {
            channel.connect(5000)
            AgentSftp(channel).cleanupUpload(stage)
        } catch(_:Exception) {false}
        finally {timeout.cancel(false);runCatching {channel.disconnect()}}
    }

    internal fun deleteFile(
        pty:Any,root:String,folderParts:List<String>,name:String,
        expected:SftpFileIdentity?=null,directory:Boolean=false,onResult:(FileRequest,SftpDelete)->Unit,
    ):FileRequest? {
        if(!AgentFiles.entryName(name)) return null
        val attempt=synchronized(lock) {
            active?.takeIf {it.setupComplete && !it.ending && (it.channel===pty || it===pty) && it.session?.isConnected==true}
        } ?: return null
        val path=folderParts.toList()
        val request=FileRequest()
        val reported=java.util.concurrent.atomic.AtomicBoolean()
        val removeSent=java.util.concurrent.atomic.AtomicBoolean()
        fun current()=synchronized(lock) {active===attempt && !attempt.ending && (attempt.channel===pty || attempt===pty)}
        val kind=if(directory) "folder" else "file"
        fun ambiguous()=SftpDelete.Failure("Could not confirm whether the $kind was deleted. Refresh the folder before trying again.")
        return try {
            val timeout=deadline.schedule({
                if(!request.canceled && reported.compareAndSet(false,true)) {
                    runCatching {request.markCanceled()?.disconnect()}
                    if(current()) onResult(request,if(removeSent.get()) ambiguous()
                        else SftpDelete.Failure("SFTP timed out before deletion. Refresh the folder before trying again."))
                }
            },20,TimeUnit.SECONDS)
            try {
                filesWorker.execute {
                    var channel:ChannelSftp?=null
                    try {
                        if(request.canceled || !current()) return@execute
                        val result=try {
                            channel=attempt.session?.openChannel("sftp") as? ChannelSftp ?: throw IOException()
                            if(!request.bind(channel)) return@execute
                            channel.connect(5000)
                            AgentSftp(channel).delete(root,path,name,expected,directory,{!request.canceled && current()}) {
                                removeSent.set(true)
                                if(request.canceled || !current()) throw java.io.InterruptedIOException()
                            }
                        } catch(error:Exception) {
                            when {
                                error is SftpException && error.id==ChannelSftp.SSH_FX_PERMISSION_DENIED ->
                                    SftpDelete.Failure("You don’t have permission to delete this $kind.")
                                removeSent.get() -> ambiguous()
                                error is SftpException && error.id==ChannelSftp.SSH_FX_NO_SUCH_FILE ->
                                    SftpDelete.Failure("The $kind no longer exists. Refresh the folder.")
                                else -> SftpDelete.Failure("Could not verify the selected $kind for deletion. Refresh the folder.")
                            }
                        }
                        if(current() && !request.canceled && reported.compareAndSet(false,true)) onResult(request,result)
                    } finally {
                        timeout.cancel(false)
                        runCatching {channel?.disconnect()}
                    }
                }
            } catch(error:RejectedExecutionException) {
                timeout.cancel(false)
                throw error
            }
            request
        } catch(_:RejectedExecutionException) {null}
    }

    internal fun createFolder(
        pty:Any,root:String,folderParts:List<String>,name:String,
        onResult:(FileRequest,SftpMkdir)->Unit,
    ):FileRequest? {
        if(!AgentFiles.newFolderName(name)) return null
        val attempt=synchronized(lock) {
            active?.takeIf {it.setupComplete && !it.ending && (it.channel===pty || it===pty) && it.session?.isConnected==true}
        } ?: return null
        val path=folderParts.toList()
        val request=FileRequest()
        val reported=java.util.concurrent.atomic.AtomicBoolean()
        val requestStarted=java.util.concurrent.atomic.AtomicBoolean()
        fun current()=synchronized(lock) {active===attempt && !attempt.ending && (attempt.channel===pty || attempt===pty)}
        fun ambiguous()=SftpMkdir.Failure("Could not confirm whether the folder was created. Refresh the folder before trying again.")
        return try {
            val timeout=deadline.schedule({
                if(!request.canceled && reported.compareAndSet(false,true)) {
                    runCatching {request.markCanceled()?.disconnect()}
                    if(current()) onResult(request,if(requestStarted.get()) ambiguous()
                        else SftpMkdir.Failure("SFTP timed out before folder creation. Refresh the folder before trying again."))
                }
            },20,TimeUnit.SECONDS)
            try {
                filesWorker.execute {
                    var channel:ChannelSftp?=null
                    try {
                        if(request.canceled || !current()) return@execute
                        val result=try {
                            channel=attempt.session?.openChannel("sftp") as? ChannelSftp ?: throw IOException()
                            if(!request.bind(channel)) return@execute
                            channel.connect(5000)
                            AgentSftp(channel).createFolder(root,path,name,{!request.canceled && current()}) {
                                requestStarted.set(true)
                                if(request.canceled || !current()) throw java.io.InterruptedIOException()
                            }
                        } catch(error:Exception) {
                            when {
                                error is SftpException && error.id==ChannelSftp.SSH_FX_PERMISSION_DENIED ->
                                    SftpMkdir.Failure("You don’t have permission to create a folder here.")
                                requestStarted.get() -> ambiguous()
                                error is SftpException && error.id==ChannelSftp.SSH_FX_NO_SUCH_FILE ->
                                    SftpMkdir.Failure("The destination folder no longer exists. Refresh the folder.")
                                else -> SftpMkdir.Failure("Could not verify the destination folder. Refresh the folder.")
                            }
                        }
                        if(current() && !request.canceled && reported.compareAndSet(false,true)) onResult(request,result)
                    } finally {
                        timeout.cancel(false)
                        runCatching {channel?.disconnect()}
                    }
                }
            } catch(error:RejectedExecutionException) {
                timeout.cancel(false)
                throw error
            }
            request
        } catch(_:RejectedExecutionException) {null}
    }

    /** List on a separate non-PTY channel without interrupting current terminal I/O. */
    internal fun listOnTransport(
        command: RemoteCommand, deadlineMs: Long = NON_PTY_DEADLINE_SECONDS * 1000L,
    ): Long? = startOperation(command, null, deadlineMs = deadlineMs)

    /** Stage a new PTY; the current PTY remains active until the replacement commits. */
    internal fun switchPty(command: RemoteCommand, columns: Int = 80, rows: Int = 24, tui:Boolean=false): Long? =
        startOperation(command, size(columns, rows, 0, 0), tui)

    internal fun switchJumpPty(command:RemoteCommand,columns:Int,rows:Int,destination:SshConfig,
        key:ByteArray,passphrase:ByteArray?):Long? {
        val pin=destination.expectedPin
        require(pin==null || isSshSha256Pin(pin))
        val credentials=JumpCredentials(destination,if(pin==null) null else key.copyOf(),
            if(pin==null) null else passphrase?.copyOf())
        return startOperation(command,size(columns,rows,0,0),tui=true,jump=credentials)
            .also { if(it==null) credentials.clear() }
    }

    /**
     * Cancel only the pending operation, not the authenticated transport or current PTY.
     * The slot is released immediately so the next command can start while the canceled
     * channel disconnects. The running command notices the cancel and does not deliver a result.
     */
    fun cancelOperation(id: Long): Boolean = synchronized(lock) {
        val attempt = active ?: return@synchronized false
        val operation = attempt.listOperations.remove(id)
            ?: attempt.switchOperation?.takeIf { it.id == id }
            ?: return@synchronized false
        if (operation.canceled) return@synchronized false
        operation.canceled = true
        operation.jumpProxy?.let {proxy -> deadline.execute {proxy.close()} }
        if (attempt.switchOperation === operation) attempt.switchOperation = null
        true
    }

    private fun startOperation(
        command: RemoteCommand, switchSize: Size?, tui:Boolean=false,
        deadlineMs: Long = NON_PTY_DEADLINE_SECONDS * 1000L,
        jump:JumpCredentials?=null,
    ): Long? {
        require(command.command.isNotBlank() && '\u0000' !in command.command) { "A terminal command is required." }
        return synchronized(lock) {
            val attempt = active ?: return@synchronized null
            val session = attempt.session ?: return@synchronized null
            val idle = attempt.keepHost && attempt.channel == null
            val livePty = attempt.pty && attempt.channel?.isConnected == true
            if (permanentlyClosed || !attempt.setupComplete || attempt.ending ||
                !session.isConnected || (!idle && !livePty)
            ) return@synchronized null
            // A PTY switch still waits for every in-flight list operation, as before.
            // List operations may run together, but never beside a staging switch.
            if (switchSize != null) {
                if (attempt.switchOperation != null || attempt.listOperations.isNotEmpty()) return@synchronized null
            } else {
                if (attempt.switchOperation != null ||
                    attempt.listOperations.size >= MAX_LIST_OPERATIONS) return@synchronized null
            }
            val operation = Operation(++nextOperation, switchSize, tui, deadlineMs)
            if (switchSize != null) attempt.switchOperation = operation
            else attempt.listOperations[operation.id] = operation
            operations.execute { runOperation(attempt, session, operation, command,jump) }
            operation.id
        }
    }

    private fun operationActive(attempt: Attempt, operation: Operation): Boolean = synchronized(lock) {
        val slot = if (operation.switchSize != null) attempt.switchOperation
            else attempt.listOperations[operation.id]
        active === attempt && !attempt.ending && slot === operation && !operation.canceled
    }

    private fun runOperation(
        attempt: Attempt, session: com.jcraft.jsch.Session, operation: Operation, command: RemoteCommand,
        jump:JumpCredentials?,
    ) {
        var opened: ChannelExec? = null
        var swapped = false
        var result: Event? = null
        var destinationSession:com.jcraft.jsch.Session?=null
        val destinationPin=jump?.let {PinnedHostKey(it.config.expectedPin)}
        try {
            if (!operationActive(attempt, operation)) return
            if(jump!=null && destinationPin!=null) {
                val client=SshTransport.newClient()
                val proxy=SshJumpProxy(session)
                operation.jumpProxy=proxy
                if(!operationActive(attempt,operation)) return
                val timeout=deadline.schedule({proxy.close()},SshTiming.foreground.connectMs.toLong(),TimeUnit.MILLISECONDS)
                try {
                    jump.key?.let {SshTransport.addIdentity(client,it,jump.passphrase)}
                    val config=jump.config
                    destinationSession=client.getSession(config.user,config.host,config.port).apply {
                        setProxy(proxy)
                        SshTransport.configure(this,destinationPin,SshTiming.foreground)
                    }
                    destinationSession.connect(SshTiming.foreground.connectMs)
                    check(destinationPin.accepted)
                } finally {
                    timeout.cancel(false)
                    jump.clear()
                    runCatching {client.removeAllIdentity()}
                }
                if(!operationActive(attempt,operation)) return
            }
            val channel = (destinationSession?:session).openChannel("exec") as ChannelExec
            opened = channel
            channel.setAgentForwarding(false)
            val switchSize = operation.switchSize
            channel.setPty(switchSize != null)
            if (switchSize != null) {
                channel.setPtyType("xterm-256color", switchSize.columns, switchSize.rows, switchSize.px, switchSize.py)
            }
            channel.setCommand(command.command)
            val stdin = if (switchSize != null) channel.outputStream else null
            channel.setOutputStream(operationSink(attempt, operation, channel, false))
            channel.setErrStream(operationSink(attempt, operation, channel, true))
            channel.connect(SshTiming.foreground.connectMs)
            if (switchSize == null) {
                command.stdin?.let {payload -> channel.outputStream.use {it.write(payload)}}
                val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(operation.deadlineMs)
                while (operationActive(attempt, operation) && !operation.overflow && !channel.isClosed &&
                    System.nanoTime() < end) Thread.sleep(25)
                result = synchronized(attempt.outputOrder) {
                    when {
                        operation.overflow -> Event.OperationFailed(operation.id, "Session list exceeds 1 MiB.", tooLarge = true)
                        !channel.isClosed -> Event.OperationFailed(
                            operation.id, "Session list did not finish within ${operation.deadlineMs / 1000} seconds.")
                        else -> Event.OperationList(operation.id, operation.stdout.toByteArray(),
                            operation.stderr.toByteArray(), channel.exitStatus.takeIf { it >= 0 })
                    }
                }
            } else {
                // A regular or jumped Herdr attach owns the pane only after its first repaint.
                val waitForFrame=operation.tui
                val waitMs=if(waitForFrame) TUI_ATTACH_READY_TIMEOUT_MS else SWITCH_GRACE_MS
                val end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(waitMs)
                while(operationActive(attempt,operation) && channel.isConnected && !operation.overflow &&
                    !(waitForFrame && operation.frameReady) && System.nanoTime()<end) Thread.sleep(15)
                val old = synchronized(attempt.outputOrder) {
                    val previous = synchronized(lock) {
                        val blocked = waitForFrame && !operation.frameReady
                        if (active !== attempt || attempt.ending || attempt.switchOperation !== operation ||
                            operation.canceled || !session.isConnected || !channel.isConnected || operation.overflow ||
                            blocked
                        ) null else {
                            val previous = attempt.channel to attempt.paneSession
                            if (previous.first == null) attempt.desiredSize = switchSize
                            attempt.pty = true
                            attempt.channel = channel
                            attempt.paneSession = destinationSession
                            attempt.input = stdin
                            attempt.switchOperation = null
                            swapped = true
                            previous
                        }
                    }
                    if (swapped) {
                        report(attempt, Event.OperationSwitched(operation.id))
                        operation.pending.forEach { report(attempt, it) }
                        operation.pending.clear()
                    }
                    previous
                }
                if (swapped) {
                    if (attempt.desiredSize != switchSize) resizePending(attempt)
                    runCatching { old?.first?.disconnect() }
                    runCatching { old?.second?.disconnect() }
                } else {
                    val tuiFailure=if(operation.tui) synchronized(attempt.outputOrder) {
                        TuiAgents.attachFailure(operation.stderr.toByteArray(),channel.exitStatus.takeIf {it>=0})
                    } else null
                    val detail = tuiFailure ?: if(operation.tui && channel.isConnected &&
                        !operation.overflow && !operation.frameReady
                    ) "Herdr did not send its first screen in time. Check the host's Herdr TUI version."
                    else "Could not attach the selected agent."
                    result = Event.OperationFailed(operation.id,
                        if (attempt.channel == null) detail else "$detail The previous terminal was kept.")
                }
            }
        } catch (_: Exception) {
            val rejected=destinationPin?.rejected
            val jumpFailure=when {
                jump==null -> null
                rejected!=null && jump.config.expectedPin!=null ->
                    "The destination’s SSH identity changed. Verify its fingerprint before retrying."
                rejected!=null -> "Verify the destination’s SSH fingerprint before connecting."
                destinationPin?.accepted==true && destinationSession?.isConnected!=true ->
                    "The destination did not accept this SSH key or the connection closed."
                else -> "Could not reach the destination through the first host. Check SSH forwarding and the saved address."
            }
            result = Event.OperationFailed(operation.id, jumpFailure ?: if (operation.switchSize == null)
                "Could not open a session-list channel." else
                if (attempt.channel == null) "Could not attach the selected agent."
                else "Could not attach the selected agent; the previous terminal was kept.",rejectedJumpPin=rejected)
        } finally {
            jump?.clear()
            if (!swapped) {
                runCatching { opened?.disconnect() }
                runCatching {destinationSession?.disconnect()}
                runCatching {operation.jumpProxy?.close()}
            }
            operation.jumpProxy=null
            val deliver = synchronized(lock) {
                val removed = if (operation.switchSize != null) {
                    (attempt.switchOperation === operation).also { if (it) attempt.switchOperation = null }
                } else {
                    attempt.listOperations.remove(operation.id) === operation
                }
                removed && active === attempt && !attempt.ending && !operation.canceled
            }
            if (deliver) result?.let { report(attempt, it) }
        }
    }

    private fun operationSink(attempt: Attempt, operation: Operation, channel: ChannelExec, stderr: Boolean) =
        object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(bytes: ByteArray, offset: Int, count: Int) {
                if (count <= 0) return
                synchronized(attempt.outputOrder) {
                    if (!isActive(attempt)) return
                    if (attempt.channel === channel) {
                        val data = bytes.copyOfRange(offset, offset + count)
                        report(attempt, if (stderr) Event.ErrorOutput(data) else Event.Output(data))
                        return
                    }
                    if (!operationActive(attempt, operation) || operation.overflow) return
                    if (operation.switchSize != null) {
                        // A remote SSH PTY can merge command diagnostics into stdout.
                        if (operation.tui && operation.stderr.size()<NON_PTY_STDERR_LIMIT)
                            operation.stderr.write(bytes, offset, minOf(count, NON_PTY_STDERR_LIMIT-operation.stderr.size()))
                        if (count > NON_PTY_STDOUT_LIMIT - operation.pendingBytes) {
                            operation.overflow = true
                        } else {
                            val data = bytes.copyOfRange(offset, offset + count)
                            operation.pending += if (stderr) Event.ErrorOutput(data) else Event.Output(data)
                            operation.pendingBytes += count
                            if (!stderr && operation.tui) operation.observeOutput(bytes,offset,count)
                        }
                    } else if (stderr) {
                        operation.stderr.write(bytes, offset, minOf(count, NON_PTY_STDERR_LIMIT - operation.stderr.size()))
                    } else if (count > NON_PTY_STDOUT_LIMIT - operation.stdout.size()) {
                        operation.overflow = true
                    } else {
                        operation.stdout.write(bytes, offset, count)
                    }
                }
            }
        }

    fun disconnect() = cancel(false)
    override fun close() = cancel(true)

    private fun cancel(close: Boolean) {
        val socket = synchronized(lock) {
            generation++
            val socket = active?.socket
            active = null
            if (close && !permanentlyClosed) {
                permanentlyClosed = true
                // Let queued tasks run their cleanup instead of dropping credential copies.
                reader.shutdown()
                operations.shutdown()
                writer.shutdown()
                filesWorker.shutdown()
                deadline.shutdown()
            }
            socket
        }
        socket?.let(::closeSocket)
    }

    private fun isActive(attempt: Attempt): Boolean = synchronized(lock) {
        active === attempt && !permanentlyClosed
    }

    private fun report(attempt: Attempt, event: Event) {
        if (isCurrent(attempt.generation)) onEvent(attempt.generation, event)
    }

    private fun runAttempt(
        attempt: Attempt, config: SshConfig, key: ByteArray?, passphrase: ByteArray?, command: RemoteCommand
    ) {
        val repository = PinnedHostKey(config.expectedPin)
        val client = SshTransport.newClient()
        var session: com.jcraft.jsch.Session? = null
        var result: Event? = null
        var commandTimer: java.util.concurrent.ScheduledFuture<*>? = null
        val timer = synchronized(lock) {
            if (active === attempt && !permanentlyClosed) {
                deadline.schedule({
                    val socket = synchronized(lock) {
                        if (active !== attempt || attempt.setupComplete) return@schedule
                        attempt.timedOut = true
                        attempt.socket
                    }
                    socket?.let(::closeSocket)
                }, SETUP_DEADLINE_SECONDS, TimeUnit.SECONDS)
            } else null
        }
        try {
            if (timer == null) return
            if (key != null) {
                try {
                    SshTransport.addIdentity(client, key, passphrase)
                } catch (_: Exception) {
                    result = Event.Failed("Could not open the private key. Check its format and passphrase.")
                    return
                } finally {
                    key.fill(0)
                    passphrase?.fill(0)
                }
            }
            if (!isActive(attempt)) return
            session = client.getSession(config.user, config.host, config.port)
            SshTransport.configure(session, repository, SshTiming.foreground)
            session.setSocketFactory(object : SocketFactory {
                override fun createSocket(host: String, port: Int): Socket {
                    val socket = Socket()
                    synchronized(lock) {
                        if (active !== attempt || attempt.timedOut) {
                            closeSocket(socket)
                            throw IOException("SSH connection cancelled")
                        }
                        attempt.socket = socket
                    }
                    socket.connect(InetSocketAddress(host, port), SshTiming.foreground.connectMs)
                    return socket
                }
                override fun getInputStream(socket: Socket): InputStream =
                    object : FilterInputStream(socket.getInputStream()) {
                        override fun read(): Int = trackRead { super.read() }
                        override fun read(bytes: ByteArray, offset: Int, size: Int): Int =
                            trackRead { super.read(bytes, offset, size) }

                        private fun trackRead(read: () -> Int): Int {
                            return try {
                                read().also { if (it < 0) attempt.transportReadFailed = true }
                            } catch (e: IOException) {
                                // JSch uses ordinary read timeouts to send its keepalive.
                                if (e !is SocketTimeoutException) attempt.transportReadFailed = true
                                throw e
                            }
                        }
                    }
                override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
            })
            session.connect(SshTiming.foreground.connectMs)
            // Defense in depth; a connection may not open a channel without a matched pin.
            check(repository.accepted)
            client.removeAllIdentity()
            if (!isActive(attempt) || attempt.timedOut) throw IOException("SSH setup interrupted")
            if (attempt.transportOnly) {
                synchronized(lock) {
                    if (active !== attempt || attempt.timedOut) throw IOException("SSH setup interrupted")
                    attempt.session = session
                    attempt.setupComplete = true
                }
                timer.cancel(false)
                report(attempt, Event.TransportReady)
                result = awaitManagedHost(attempt, session)
                return
            }
            val channel = session.openChannel("exec") as ChannelExec
            channel.setPty(attempt.pty)
            channel.setAgentForwarding(false)
            val dimensions = attempt.desiredSize
            if (attempt.pty) {
                channel.setPtyType("xterm-256color", dimensions.columns, dimensions.rows, dimensions.px, dimensions.py)
            }
            channel.setCommand(command.command)
            val stdin = channel.outputStream
            attempt.channel = channel
            channel.setOutputStream(outputSink(attempt, channel, stderr = false))
            // PTYs generally route both streams to stdout. SSH extended data, if
            // present, remains distinct so a non-PTY caller can safely parse JSON.
            channel.setErrStream(outputSink(attempt, channel, stderr = true))
            channel.connect(SshTiming.foreground.connectMs)
            if (!attempt.pty) command.stdin?.let {payload -> stdin.use {it.write(payload)}}
            synchronized(lock) {
                if (active !== attempt || attempt.timedOut) throw IOException("SSH setup interrupted")
                attempt.setupComplete = true
                attempt.session = session
                attempt.input = stdin
                if (!attempt.pty) {
                    commandTimer = deadline.schedule({
                        val socket = synchronized(lock) {
                            if (active !== attempt || attempt.channel?.isClosed != false) return@schedule
                            attempt.commandTimedOut = true
                            attempt.socket
                        }
                        socket?.let(::closeSocket)
                    }, NON_PTY_DEADLINE_SECONDS, TimeUnit.SECONDS)
                }
            }
            timer.cancel(false)
            if (attempt.pty && attempt.desiredSize != dimensions) resizePending(attempt)
            report(attempt, Event.Connected)
            if (attempt.keepHost) {
                result = awaitManagedHost(attempt, session)
                return
            }
            while (synchronized(lock) {
                val current = attempt.channel
                if (active === attempt && session.isConnected && current?.isClosed == false) true
                else { attempt.ending = true; false }
            }) Thread.sleep(50)
            val status = attempt.channel?.exitStatus?.takeIf { it >= 0 }
            result = if (transportLost(attempt, session, status)) Event.TransportLost else Event.Closed(status)
        } catch (_: Exception) {
            val actual = repository.rejected
            result = when {
                actual != null -> Event.RejectedHostKey(actual, config.expectedPin)
                attempt.timedOut -> Event.Failed("SSH setup timed out.")
                repository.accepted && transportLost(attempt, session, attempt.channel?.exitStatus?.takeIf { it >= 0 }) ->
                    Event.TransportLost
                !repository.accepted -> Event.Failed("Could not verify the SSH host. Check the address, port, and server host-key support.")
                session?.isConnected != true -> Event.Failed("SSH authentication failed or the connection was lost. Check the username, key, and passphrase.")
                else -> Event.Failed("Could not open the remote terminal.")
            }
        } finally {
            timer?.cancel(false)
            commandTimer?.cancel(false)
            key?.fill(0)
            passphrase?.fill(0)
            attempt.input = null
            attempt.socket?.let(::closeSocket)
            runCatching { attempt.channel?.disconnect() }
            val paneSession=synchronized(lock) {attempt.paneSession.also {attempt.paneSession=null}}
            runCatching { paneSession?.disconnect() }
            runCatching { session?.disconnect() }
            runCatching { client.removeAllIdentity() }
            synchronized(lock) { if (active === attempt) active = null }
            val outcome = when {
                attempt.outputExceeded -> Event.Failed("Session list exceeds 1 MiB.")
                attempt.commandTimedOut -> Event.Failed("Session list did not finish within 30 seconds.")
                else -> result
            }
            synchronized(attempt.outputOrder) { outcome?.let { report(attempt, it) } }
        }
    }

    /** Leave the SSH transport available for roster operations when only the PTY ends. */
    private fun awaitManagedHost(attempt: Attempt, session: com.jcraft.jsch.Session): Event? {
        while (true) {
            val keepRunning = synchronized(attempt.outputOrder) {
                var endedPaneSession:com.jcraft.jsch.Session?=null
                val ended = synchronized(lock) {
                    if (active !== attempt || !session.isConnected ||
                        attempt.transportReadFailed || attempt.socket?.isClosed == true
                    ) {
                        attempt.ending = true
                        null
                    } else {
                        val channel = attempt.channel
                        // Let an in-flight switch commit or fail before clearing its old PTY.
                        if (channel?.isClosed == true && attempt.switchOperation == null) {
                            attempt.channel = null
                            endedPaneSession=attempt.paneSession
                            attempt.paneSession=null
                            attempt.input = null
                            attempt.pty = false
                            Event.TerminalEnded(channel, channel.exitStatus.takeIf { it >= 0 })
                        } else null
                    }
                }
                runCatching {endedPaneSession?.disconnect()}
                ended?.let { report(attempt, it) }
                !attempt.ending
            }
            if (!keepRunning) break
            Thread.sleep(50)
        }
        if (!isActive(attempt)) return null
        return if (attempt.pty) Event.TransportLost else Event.Failed("The SSH connection to the host closed.")
    }

    private fun transportLost(attempt: Attempt, session: com.jcraft.jsch.Session?, exitStatus: Int?): Boolean {
        if (!attempt.pty || !attempt.setupComplete || exitStatus != null || session == null || !isActive(attempt)) {
            return false
        }
        // JSch tears down channels before clearing isConnected. If the socket
        // just failed, let that state transition finish before treating this
        // as an ordinary channel close without an exit status.
        if (session.isConnected && (attempt.transportReadFailed || attempt.socket?.isClosed == true)) {
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
            while (session.isConnected && isActive(attempt) && System.nanoTime() < until) {
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return !session.isConnected && isActive(attempt)
    }

    private fun outputSink(attempt: Attempt, channel: ChannelExec, stderr: Boolean) = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            synchronized(attempt.outputOrder) {
                if (count <= 0 || !isActive(attempt) || attempt.channel !== channel) return
                val admitted = if (attempt.pty) count else if (stderr) {
                    minOf(count, NON_PTY_STDERR_LIMIT - attempt.stderrBytes).also { attempt.stderrBytes += it }
                } else {
                    val remaining = NON_PTY_STDOUT_LIMIT - attempt.stdoutBytes
                    if (count > remaining) {
                        attempt.outputExceeded = true
                        attempt.socket?.let(::closeSocket)
                        return
                    }
                    count.also { attempt.stdoutBytes += it }
                }
                if (admitted > 0) {
                    val data = bytes.copyOfRange(offset, offset + admitted)
                    report(attempt, if (stderr) Event.ErrorOutput(data) else Event.Output(data))
                }
            }
        }
    }

    private fun applySize(channel: ChannelExec, dimensions: Size) =
        channel.setPtySize(dimensions.columns, dimensions.rows, dimensions.px, dimensions.py)

    private fun closeSocket(socket: Socket) { runCatching { socket.close() } }

    private fun size(columns: Int, rows: Int, px: Int, py: Int) =
        Size(columns.coerceIn(1, 1000), rows.coerceIn(1, 1000), px.coerceAtLeast(0), py.coerceAtLeast(0))

    private companion object {
        const val SETUP_DEADLINE_SECONDS = 20L
        const val SWITCH_GRACE_MS = 200L
        // A stalled or incompatible TUI that never renders is not safe to
        // promote. This is only a failure deadline, not a fixed switch delay.
        const val TUI_ATTACH_READY_TIMEOUT_MS = 12_000L
        const val NON_PTY_DEADLINE_SECONDS = 30L
        const val NON_PTY_STDOUT_LIMIT = 1024 * 1024
        const val NON_PTY_STDERR_LIMIT = 8192
        const val MAX_LIST_OPERATIONS = 8
        const val MAX_KEY_BYTES = 128 * 1024
        const val MAX_INPUT_BYTES = 64 * 1024
    }
}

internal fun sshSha256Fingerprint(wireKey: ByteArray): String =
    "SHA256:" + Base64.getEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(wireKey))

internal fun isSshSha256Pin(pin: String): Boolean {
    if (!pin.startsWith("SHA256:") || pin.length != 50) return false
    val encoded = pin.substring(7)
    val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { return false }
    return bytes.size == 32 && Base64.getEncoder().withoutPadding().encodeToString(bytes) == encoded
}

internal class PinnedHostKey(private val expected: String?) : HostKeyRepository {
    var accepted = false
        private set
    var rejected: String? = null
        private set

    override fun check(host: String, key: ByteArray): Int {
        val actual = sshSha256Fingerprint(key)
        accepted = expected != null && MessageDigest.isEqual(actual.toByteArray(Charsets.US_ASCII),
            expected.toByteArray(Charsets.US_ASCII))
        if (accepted) return HostKeyRepository.OK
        rejected = actual
        return if (expected == null) HostKeyRepository.NOT_INCLUDED else HostKeyRepository.CHANGED
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) = error("This pin repository never adds a host key.")
    override fun remove(host: String?, type: String?) = error("This pin repository is immutable.")
    override fun remove(host: String?, type: String?, key: ByteArray?) = error("This pin repository is immutable.")
    override fun getKnownHostsRepositoryID() = "explicit fingerprint pin"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

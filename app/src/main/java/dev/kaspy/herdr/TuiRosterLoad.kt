package dev.kaspy.herdr

/**
 * Reads a Herdr TUI roster without holding the local rows for the machine catalog.
 *
 * `api snapshot` is published as soon as it succeeds. `machine list` is a later
 * command and can be cancelled when a terminal switch or leaving the roster needs
 * the SSH slot. The snapshot read itself is tracked the same way: a tap or leaving
 * the roster cancels it, including a legacy fallback that has already started.
 * That fallback runs only when the CLI reports that `api snapshot` is not a command.
 * A timeout or an oversized body is a failure of a command the host does have.
 */
internal interface TuiCommandTransport {
    fun start(command: RemoteCommand): Long?
    fun cancel(id: Long)
    fun track(id: Long, handler: (SshOperationResult) -> Unit)
}

internal class TuiRosterLoad(private val transport: TuiCommandTransport) {
    private val lock = Any()
    private var catalogGeneration = 0
    private var catalogOp: Long? = null
    private var readGeneration = 0
    private var readOp: Long? = null

    fun readSnapshot(
        session: String?,
        onSnapshot: (String) -> Unit,
        onFailure: () -> Unit,
        onStarted: (Long) -> Unit = {},
    ): Boolean = startRead(
        TuiAgents.listCommand(session),
        TuiAgents.legacyListCommand(session),
        onSnapshot,
        onFailure,
        onStarted,
    )

    /**
     * Agent Details for a remote terminal. The local roster cannot contain
     * `remote:<machine>:<terminal>`, so this reads that machine's own snapshot
     * and does not fall back to the local agent list.
     */
    fun readRemote(
        machineId: String,
        onSnapshot: (String) -> Unit,
        onFailure: () -> Unit,
        onStarted: (Long) -> Unit = {},
    ): Boolean = startRead(TuiAgents.probeCommand(machineId), null, onSnapshot, onFailure, onStarted)

    /** Drops an in-flight snapshot or legacy read. True when a command was cancelled. */
    fun cancelRead(): Boolean = synchronized(lock) {
        readGeneration++
        val id = readOp
        readOp = null
        if (id != null) transport.cancel(id)
        id != null
    }

    /** Drops an in-flight catalog command so a terminal switch can take the SSH slot. */
    fun cancelCatalog() {
        synchronized(lock) {
            catalogGeneration++
            catalogOp?.let { transport.cancel(it) }
            catalogOp = null
        }
    }

    /**
     * The caller has already published the local snapshot. A catalog that finishes
     * after [cancelCatalog] is ignored.
     */
    fun followCatalog(onCatalog: (String) -> Unit) {
        val generation = synchronized(lock) {
            catalogGeneration++
            catalogOp?.let { transport.cancel(it) }
            catalogGeneration
        }
        val id = transport.start(TuiAgents.catalogCommand()) ?: return
        synchronized(lock) {
            if (generation != catalogGeneration) {
                transport.cancel(id)
                return
            }
            catalogOp = id
        }
        transport.track(id) { result ->
            val accept = synchronized(lock) {
                val current = generation == catalogGeneration && catalogOp == id
                if (current) catalogOp = null
                current
            }
            if (!accept) return@track
            val text = (result as? SshOperationResult.Listed)?.event
                ?.takeIf { it.exitStatus == 0 }?.stdout?.toString(Charsets.UTF_8) ?: return@track
            onCatalog(text)
        }
    }

    private fun startRead(
        command: RemoteCommand,
        fallback: RemoteCommand?,
        onSnapshot: (String) -> Unit,
        onFailure: () -> Unit,
        onStarted: (Long) -> Unit,
    ): Boolean {
        val generation = synchronized(lock) {
            readGeneration++
            readOp?.let { transport.cancel(it) }
            readOp = null
            readGeneration
        }
        val id = transport.start(command) ?: return false
        val current = synchronized(lock) {
            if (generation != readGeneration) {
                transport.cancel(id)
                false
            } else {
                readOp = id
                true
            }
        }
        if (!current) return false
        onStarted(id)
        transport.track(id) { result ->
            val accept = synchronized(lock) {
                val ongoing = generation == readGeneration && readOp == id
                if (ongoing) readOp = null
                ongoing
            }
            if (!accept) return@track
            val text = (result as? SshOperationResult.Listed)?.event
                ?.takeIf { it.exitStatus == 0 }?.stdout?.toString(Charsets.UTF_8)
            when {
                text != null -> onSnapshot(text)
                fallback != null && snapshotCommandUnavailable(result) ->
                    if (!startRead(fallback, null, onSnapshot, onFailure, onStarted)) onFailure()
                else -> onFailure()
            }
        }
        return true
    }
}

/**
 * Herdr exits 2 and names the missing command. A timeout, a 1 MiB overflow, and a
 * running server's own error are not this signal, so they must not start the legacy list.
 */
internal fun snapshotCommandUnavailable(result: SshOperationResult): Boolean {
    val event = (result as? SshOperationResult.Listed)?.event ?: return false
    if (event.exitStatus != 2) return false
    val stderr = event.stderr.toString(Charsets.UTF_8).lowercase()
    return "unknown command: api" in stderr ||
        "unrecognized subcommand 'api'" in stderr ||
        "unrecognized subcommand 'snapshot'" in stderr
}

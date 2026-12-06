package dev.kaspy.herdr

/**
 * Reads a Herdr TUI roster without holding the local rows for the machine catalog.
 *
 * `api snapshot` is published as soon as it succeeds. `machine list` is a later
 * command and can be cancelled when a terminal switch or leaving the roster needs
 * the SSH slot. A host without `api snapshot` uses the same four-command legacy
 * list for every caller of [readSnapshot].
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
        val id = transport.start(command) ?: return false
        onStarted(id)
        transport.track(id) { result ->
            val text = (result as? SshOperationResult.Listed)?.event
                ?.takeIf { it.exitStatus == 0 }?.stdout?.toString(Charsets.UTF_8)
            when {
                text != null -> onSnapshot(text)
                fallback != null -> if (!startRead(fallback, null, onSnapshot, onFailure, onStarted)) onFailure()
                else -> onFailure()
            }
        }
        return true
    }
}

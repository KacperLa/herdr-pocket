package dev.kaspy.herdr

import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved SSH machines from `herdr machine list --json`.
 *
 * Herdr keeps this catalog on the client, not in `api snapshot`. A machine is
 * shown whether or not its remote server answered, matching the TUI sidebar.
 * Herdr's CLI does not report the TUI's live connecting or reconnecting state.
 * Pocket uses its own probe: connecting on the first check, reconnecting when a
 * later check is in flight, and a stale copy of the last snapshot while the
 * machine cannot be reached.
 */
enum class RemoteConnection(val label: String) {
    ONLINE("online"),
    CONNECTING("connecting"),
    RECONNECTING("reconnecting"),
    AUTH("auth"),
    ATTENTION("error"),
    DISABLED("disabled"),
    UNCHECKED("not checked"),
}

data class RemoteMachine(
    val id: String,
    val label: String,
    val target: String,
    val host: String,
    val session: String,
    val enabled: Boolean,
    val selected: Boolean,
    val connection: RemoteConnection,
    val catalogIndex: Int,
    val stale: Boolean = false,
    val snapshotAtMs: Long? = null,
)

internal data class RemoteProbe(val id: String, val status: String, val snapshot: String?)

internal data class RemoteRoster(
    val local: String,
    val machines: List<RemoteMachine>,
    val probes: List<RemoteProbe>,
)

internal sealed interface RemoteOpen {
    data class Launch(val command: String) : RemoteOpen
    data class Unavailable(val message: String) : RemoteOpen
}

internal data class RememberedSnapshot(val id: String, val snapshot: String, val observedAtMs: Long)

internal data class ProjectedRemotes(
    val machines: List<RemoteMachine>,
    val sessions: List<CoreSession>,
    val memory: List<RememberedSnapshot>,
)

internal object RemoteMachines {
    /** How many saved machines one SSH command probes at once. The catalog itself is not capped. */
    const val PROBE_BATCH = 4
    private const val MAX_PROBES = 64
    private val profileId = Regex("[0-9a-f]{32}")

    fun unwrap(text: String): RemoteRoster? {
        if (!text.startsWith("POCKET1\n")) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        var index = 0
        fun line(): String {
            val start = index
            while (index < bytes.size && bytes[index] != '\n'.code.toByte()) index++
            val value = bytes.copyOfRange(start, index).toString(Charsets.UTF_8)
            require(index < bytes.size) { "truncated remote roster" }
            index++
            return value
        }
        fun blob(): String {
            val count = line().toInt()
            require(count in 0..bytes.size - index) { "truncated remote roster" }
            val value = bytes.copyOfRange(index, index + count).toString(Charsets.UTF_8)
            index += count
            require(index < bytes.size && bytes[index] == '\n'.code.toByte()) { "truncated remote roster" }
            index++
            return value
        }
        require(line() == "POCKET1")
        val local = blob()
        val listed = blob()
        val count = line().toInt()
        val probes = readProbes(count, ::line, ::blob)
        return RemoteRoster(local, machinesFrom(listed, probes), probes)
    }

    /** Probe results for one batch. This frame has no local snapshot. */
    fun unwrapProbes(text: String): List<RemoteProbe>? {
        if (!text.startsWith("POCKET2\n")) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        var index = 0
        fun line(): String {
            val start = index
            while (index < bytes.size && bytes[index] != '\n'.code.toByte()) index++
            val value = bytes.copyOfRange(start, index).toString(Charsets.UTF_8)
            require(index < bytes.size) { "truncated remote probe" }
            index++
            return value
        }
        fun blob(): String {
            val count = line().toInt()
            require(count in 0..bytes.size - index) { "truncated remote probe" }
            val value = bytes.copyOfRange(index, index + count).toString(Charsets.UTF_8)
            index += count
            require(index < bytes.size && bytes[index] == '\n'.code.toByte()) { "truncated remote probe" }
            index++
            return value
        }
        require(line() == "POCKET2")
        return readProbes(line().toInt(), ::line, ::blob)
    }

    private fun readProbes(count: Int, line: () -> String, blob: () -> String): List<RemoteProbe> {
        require(count in 0..MAX_PROBES) { "too many remote probes" }
        return (0 until count).map {
            val id = line()
            require(profileId.matches(id)) { "invalid remote machine id" }
            val status = line()
            require(status == "ok" || status == "auth" || status == "error" || status == "omit") { "invalid remote probe" }
            val snapshot = blob()
            RemoteProbe(id, status, snapshot.takeIf { status == "ok" })
        }
    }

    fun localSnapshot(text: String): String =
        if (text.startsWith("POCKET1\n")) runCatching { unwrap(text)?.local ?: text }.getOrDefault(text) else text

    /** Host portion of an SSH target, using Herdr's default machine-name rules. */
    fun hostLabel(target: String): String {
        val stripped = target.removePrefix("ssh://")
        val usedUrl = stripped.length != target.length
        val authority = if (usedUrl) stripped.trimEnd('/') else target
        val host = authority.substringAfterLast('@', authority)
        val bare = when {
            !usedUrl -> host
            host.startsWith("[") -> host.removePrefix("[").substringBefore(']').ifEmpty { host }
            else -> host.substringBefore(':')
        }
        return bare.ifBlank { target }
    }

    fun safeTarget(target: String): Boolean =
        target.isNotEmpty() && target.length <= 1024 && !target.startsWith('-') &&
            target.none(Char::isISOControl)

    fun unavailableMessage(machine: RemoteMachine): String = when (machine.connection) {
        RemoteConnection.AUTH ->
            "${machine.label} needs SSH authentication on the Herdr host. Sign in from the Herdr terminal, then refresh."
        RemoteConnection.DISABLED -> "${machine.label} is disabled in Herdr."
        RemoteConnection.ATTENTION -> "${machine.label} is not reachable from the Herdr host."
        RemoteConnection.CONNECTING -> "Pocket is checking ${machine.label}."
        RemoteConnection.RECONNECTING ->
            "Pocket is checking ${machine.label} again. The last snapshot is still shown."
        RemoteConnection.UNCHECKED -> "${machine.label} has not been checked yet."
        RemoteConnection.ONLINE -> "${machine.label} could not be opened."
    }

    private fun machinesFrom(json: String, probes: List<RemoteProbe>): List<RemoteMachine> {
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        val machines = ArrayList<RemoteMachine>()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val machine = machine(row, probes) ?: continue
            if (!seen.add(machine.id)) continue
            machines += machine.copy(catalogIndex = machines.size)
        }
        return machines
    }

    private fun machine(row: JSONObject, probes: List<RemoteProbe>): RemoteMachine? {
        val id = (row.opt("id") as? String)?.takeIf(profileId::matches) ?: return null
        val target = (row.opt("target") as? String)?.takeIf(::safeTarget) ?: return null
        val label = text(row.opt("label"), 128) ?: hostLabel(target).ifBlank { id }
        val session = text(row.opt("session"), 64) ?: "default"
        val enabled = if (row.has("enabled")) row.optBoolean("enabled") else true
        val selected = row.optBoolean("selected", false)
        val probe = probes.firstOrNull { it.id == id }
        val connection = when {
            !enabled -> RemoteConnection.DISABLED
            probe == null -> RemoteConnection.UNCHECKED
            probe.status == "ok" -> RemoteConnection.ONLINE
            probe.status == "auth" -> RemoteConnection.AUTH
            probe.status == "omit" -> RemoteConnection.UNCHECKED
            else -> RemoteConnection.ATTENTION
        }
        return RemoteMachine(id, label, target, hostLabel(target), session, enabled, selected, connection, 0)
    }

    private fun text(value: Any?, limit: Int): String? =
        (value as? String)?.filterNot(Char::isISOControl)?.trim()?.take(limit)?.ifBlank { null }
}

internal fun remoteSnapshotAge(snapshotAtMs: Long, nowMs: Long): String? {
    val elapsed = nowMs - snapshotAtMs
    if (elapsed < 0) return null
    val seconds = elapsed / 1000
    return when {
        seconds < 45 -> "just now"
        seconds < 90 * 60 -> "${maxOf(1, seconds / 60)}m"
        seconds < 36 * 3600 -> "${seconds / 3600}h"
        else -> "${seconds / 86400}d"
    }
}

internal fun remoteMachineCaption(machine: RemoteMachine, nowMs: Long = System.currentTimeMillis()): String {
    val host = machine.host.takeIf { it.isNotBlank() && !it.equals(machine.label, ignoreCase = true) }
    return listOfNotNull(machine.label, host, remoteStateLabel(machine, nowMs)).joinToString(" · ")
}

internal fun remoteMachineDetail(machine: RemoteMachine, nowMs: Long = System.currentTimeMillis()): String {
    val host = machine.host.takeIf { it.isNotBlank() && !it.equals(machine.label, ignoreCase = true) }
    return listOfNotNull(host, remoteStateLabel(machine, nowMs)).joinToString(" · ")
}

private fun remoteStateLabel(machine: RemoteMachine, nowMs: Long): String? {
    val state = machine.connection.takeIf { it != RemoteConnection.ONLINE }?.label
    val age = if (machine.stale) machine.snapshotAtMs?.let { remoteSnapshotAge(it, nowMs) } else null
    val stale = if (machine.stale) "stale" else null
    return listOfNotNull(state, stale, age).joinToString(" · ").ifBlank { null }
}

/** How a roster row on a saved machine can be opened. Null means it is a local session. */
internal fun remoteOpen(session: CoreSession): RemoteOpen? {
    val machine = session.remoteMachine ?: return null
    if (machine.connection != RemoteConnection.ONLINE) {
        return RemoteOpen.Unavailable(RemoteMachines.unavailableMessage(machine))
    }
    return runCatching { RemoteOpen.Launch(TuiAgents.remoteLaunchCommand(machine)) }
        .getOrElse { RemoteOpen.Unavailable(RemoteMachines.unavailableMessage(machine)) }
}

/**
 * Enabled machines in [priority] order, then the rest of [catalogIds].
 * Priority ids that are not in the catalog are ignored.
 */
internal fun probeQueue(catalogIds: List<String>, priority: List<String> = emptyList()): List<String> {
    val catalog = catalogIds.distinct()
    val known = catalog.toSet()
    val first = priority.distinct().filter { it in known }
    val leading = first.toSet()
    return first + catalog.filter { it !in leading }
}

internal fun remoteMachineIdFromRosterKey(key: String): String? {
    val id = when {
        key.startsWith("machine:") && key != "machine:local" -> key.removePrefix("machine:")
        key.startsWith("workspace:remote:") -> key.removePrefix("workspace:remote:").substringBefore(':')
        key.startsWith("terminal:remote:") -> key.removePrefix("terminal:remote:").substringBefore(':')
        key.startsWith("remote:") -> key.removePrefix("remote:").substringBefore(':')
        else -> return null
    }
    return id.takeIf { Regex("[0-9a-f]{32}").matches(it) }
}

/**
 * Fold one catalog and any probe results into the machines and sessions to show.
 * A fresh catalog row is unchecked. A remembered snapshot stays visible, marked
 * stale, until a new snapshot parses. [probingIds] are the batch in flight.
 */
internal fun projectRemotes(
    machines: List<RemoteMachine>,
    probes: List<RemoteProbe>,
    probingIds: Set<String>,
    memory: List<RememberedSnapshot>,
    nowMs: Long,
    parse: (String) -> List<CoreSession>?,
): ProjectedRemotes {
    val remembered = memory.associateBy { it.id }.toMutableMap()
    val sessions = ArrayList<CoreSession>()
    val projected = machines.map { machine ->
        val prior = remembered[machine.id]
        if (!machine.enabled) {
            remembered.remove(machine.id)
            return@map machine.copy(connection = RemoteConnection.DISABLED, stale = false, snapshotAtMs = null)
        }
        val probe = probes.firstOrNull { it.id == machine.id }
        when {
            probe != null -> applyProbe(machine, probe, prior, nowMs, parse, remembered, sessions)
            machine.id in probingIds -> markProbing(machine, prior, parse, sessions)
            freshCatalogRow(machine) && prior != null -> showRemembered(machine, RemoteConnection.UNCHECKED, prior, parse, sessions)
            freshCatalogRow(machine) -> machine.copy(connection = RemoteConnection.UNCHECKED, stale = false, snapshotAtMs = null)
            else -> {
                if ((machine.connection == RemoteConnection.ONLINE || machine.stale) && prior != null)
                    sessions += sessionsFrom(prior.snapshot, machine, parse)
                machine
            }
        }
    }
    val ids = machines.map { it.id }.toSet()
    return ProjectedRemotes(projected, sessions, remembered.values.filter { it.id in ids })
}

private fun freshCatalogRow(machine: RemoteMachine): Boolean =
    machine.connection == RemoteConnection.UNCHECKED && !machine.stale && machine.snapshotAtMs == null

private fun applyProbe(
    machine: RemoteMachine,
    probe: RemoteProbe,
    prior: RememberedSnapshot?,
    nowMs: Long,
    parse: (String) -> List<CoreSession>?,
    remembered: MutableMap<String, RememberedSnapshot>,
    sessions: MutableList<CoreSession>,
): RemoteMachine = when (probe.status) {
    "ok" -> {
        val snapshot = probe.snapshot
        val parsed = snapshot?.let(parse)
        if (snapshot != null && parsed != null) {
            val shown = machine.copy(connection = RemoteConnection.ONLINE, stale = false, snapshotAtMs = nowMs)
            remembered[machine.id] = RememberedSnapshot(machine.id, snapshot, nowMs)
            sessions += parsed.map { it.copy(address = "remote:${machine.id}:${it.address}", remoteMachine = shown) }
            shown
        } else showRemembered(machine, RemoteConnection.ATTENTION, prior, parse, sessions)
    }
    "auth" -> showRemembered(machine, RemoteConnection.AUTH, prior, parse, sessions)
    "omit" -> showRemembered(machine, RemoteConnection.UNCHECKED, prior, parse, sessions)
    else -> showRemembered(machine, RemoteConnection.ATTENTION, prior, parse, sessions)
}

private fun markProbing(
    machine: RemoteMachine,
    prior: RememberedSnapshot?,
    parse: (String) -> List<CoreSession>?,
    sessions: MutableList<CoreSession>,
): RemoteMachine {
    val connection = if (prior == null) RemoteConnection.CONNECTING else RemoteConnection.RECONNECTING
    val shown = machine.copy(connection = connection, stale = prior != null, snapshotAtMs = prior?.observedAtMs)
    if (prior != null) sessions += sessionsFrom(prior.snapshot, shown, parse)
    return shown
}

private fun showRemembered(
    machine: RemoteMachine,
    connection: RemoteConnection,
    prior: RememberedSnapshot?,
    parse: (String) -> List<CoreSession>?,
    sessions: MutableList<CoreSession>,
): RemoteMachine {
    val shown = machine.copy(connection = connection, stale = prior != null, snapshotAtMs = prior?.observedAtMs)
    if (prior != null) sessions += sessionsFrom(prior.snapshot, shown, parse)
    return shown
}

private fun sessionsFrom(snapshot: String, machine: RemoteMachine, parse: (String) -> List<CoreSession>?): List<CoreSession> =
    parse(snapshot).orEmpty().map { it.copy(address = "remote:${machine.id}:${it.address}", remoteMachine = machine) }

/** Catalog order, with visible machines moved ahead of the ones still waiting. */
internal class RemoteProbeQueue {
    private val waiting = ArrayList<String>()
    private val retryAlone = HashSet<String>()
    private var transport: Any? = null
    var inflight: List<String> = emptyList()
        private set
    var memory: List<RememberedSnapshot> = emptyList()

    // A terminal switch replaces the PTY, not this identity. Never reuse cached
    // machine IDs and agents on another authenticated connection.
    fun scopeTo(current: Any?) {
        if (current == null || current !== transport) {
            memory = emptyList()
            reset(emptyList())
        }
        transport = current
    }

    fun reset(enabledIds: List<String>, priority: List<String> = emptyList()) {
        inflight = emptyList()
        waiting.clear()
        retryAlone.clear()
        waiting += probeQueue(enabledIds, priority)
    }

    fun prioritize(priority: List<String>) {
        if (waiting.isEmpty() || priority.isEmpty()) return
        val reordered = probeQueue(waiting.toList(), priority)
        waiting.clear()
        waiting += reordered
    }

    fun takeBatch(limit: Int = RemoteMachines.PROBE_BATCH): List<String> {
        if (inflight.isNotEmpty() || waiting.isEmpty()) return emptyList()
        val batch = if (waiting.first() in retryAlone) waiting.take(1)
            else waiting.take(limit).takeWhile { it !in retryAlone }
        repeat(batch.size) { waiting.removeAt(0) }
        inflight = batch
        return batch
    }

    fun requeueInflight() {
        if (inflight.isEmpty()) return
        waiting.addAll(0, inflight)
        inflight = emptyList()
    }

    fun finishInflight(omitted: List<String> = emptyList()) {
        val finished = inflight
        inflight = emptyList()
        retryAlone.removeAll(finished.toSet())
        // A batch may fill even though each snapshot fits on its own. Retry
        // only batch omissions; an oversized singleton must not loop.
        if (finished.size > 1) {
            val retry = finished.filter { it in omitted }
            retryAlone.addAll(retry)
            waiting.addAll(retry)
        }
    }
}

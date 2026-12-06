package dev.kaspy.herdr

import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved SSH machines from `herdr machine list --json`.
 *
 * Herdr keeps this catalog on the client, not in `api snapshot`. A machine is
 * shown whether or not its remote server answered, matching the TUI sidebar.
 * Pocket probes at most [PROBE_LIMIT] enabled machines per refresh.
 */
enum class RemoteConnection(val label: String) {
    ONLINE("online"),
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

internal object RemoteMachines {
    const val PROBE_LIMIT = 8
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
        require(count in 0..PROBE_LIMIT) { "too many remote probes" }
        val probes = (0 until count).map {
            val id = line()
            require(profileId.matches(id)) { "invalid remote machine id" }
            val status = line()
            require(status == "ok" || status == "auth" || status == "error") { "invalid remote probe" }
            val snapshot = blob()
            RemoteProbe(id, status, snapshot.takeIf { status == "ok" })
        }
        return RemoteRoster(local, machinesFrom(listed, probes), probes)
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
        RemoteConnection.UNCHECKED ->
            "${machine.label} was not checked. Pocket checks the first $PROBE_LIMIT enabled machines."
        RemoteConnection.ONLINE -> "${machine.label} could not be opened."
    }

    private fun machinesFrom(json: String, probes: List<RemoteProbe>): List<RemoteMachine> {
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        if (array.length() > 64) return emptyList()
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
            else -> RemoteConnection.ATTENTION
        }
        return RemoteMachine(id, label, target, hostLabel(target), session, enabled, selected, connection, 0)
    }

    private fun text(value: Any?, limit: Int): String? =
        (value as? String)?.filterNot(Char::isISOControl)?.trim()?.take(limit)?.ifBlank { null }
}

internal fun remoteMachineCaption(machine: RemoteMachine): String {
    val host = machine.host.takeIf { it.isNotBlank() && !it.equals(machine.label, ignoreCase = true) }
    val state = machine.connection.takeIf { it != RemoteConnection.ONLINE }?.label
    return listOfNotNull(machine.label, host, state).joinToString(" · ")
}

internal fun remoteMachineDetail(machine: RemoteMachine): String {
    val host = machine.host.takeIf { it.isNotBlank() && !it.equals(machine.label, ignoreCase = true) }
    val state = machine.connection.takeIf { it != RemoteConnection.ONLINE }?.label
    return listOfNotNull(host, state).joinToString(" · ")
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

package dev.kaspy.herdr

import org.json.JSONObject

data class CoreSession(
    val address:String,
    val name:String,
    val state:String,
    val agent:String,
    val status:String?,
    val description:String?=null,
    val workingDirectory:String?=null,
    val tuiLocation:TuiLocation?=null,
    val isAgent:Boolean=agent.isNotBlank(),
    val rosterPlacement:RosterPlacement?=null,
    val attentionRecency:ULong?=null,
    val spacesName:String?=null,
    val spacesPath:String?=null,
    val compactDescription:String?=description,
    val tuiAgentName:String?=null,
    val remoteMachine:RemoteMachine?=null,
)
object CoreSessions {
    // Pinned to herdr-core c7517808d64f06609e4ecf0db1757005373cc3a3 CLI compact JSON.
    // "status" is the flattened status word string and only agents report one.
    fun parse(json:String):List<CoreSession> {
        val root=JSONObject(json)
        require(root.has("terminals") && root.has("hidden_finished")) { "Unsupported Core list format" }
        val array=root.getJSONArray("terminals")
        require(array.length()<=1000) { "Too many terminals" }
        return (0 until array.length()).map { i ->
            val item=array.getJSONObject(i)
            val address=item.getString("address")
            require(address.length in 1..256 && address.none { it.isISOControl() }) { "Invalid terminal address" }
            val status=(item.opt("status") as? String)?.takeIf {it.isNotBlank()}
            val provider=(item.opt("agent") as? String).orEmpty()
            CoreSession(address,item.optString("name",address).takeIf {item.opt("name") is String && it.isNotBlank()}
                ?: address,item.getString("state"),provider,status,isAgent=status!=null,
                attentionRecency=reportedSequence(item.opt("status_ms")),
                spacesPath=displayCorePath(item.optJSONObject("foreground")?.opt("cwd")) ?: displayCorePath(item.opt("cwd")))
        }
    }
    private fun displayCorePath(value:Any?):String? =
        (value as? String)?.filterNot(Char::isISOControl)?.take(1024)?.takeIf {it.isNotBlank()}

    fun autoAttach(sessions: List<CoreSession>, rememberedAddress: String?): CoreSession? {
        val live = sessions.filter { it.state == "live" }
        return live.singleOrNull { it.address == rememberedAddress }
            ?: live.singleOrNull { it.name == "main" }
            ?: live.singleOrNull()
    }

    internal fun rememberedSessionKey(endpoint: HostEndpoint, user: String): String =
        "recent-session:${endpoint.display}:${user.trim()}"

    internal fun createdShell(sessions:List<CoreSession>,name:String):CoreSession? =
        sessions.filter {it.state=="live" && it.name==name}.singleOrNull()

    // SSH exec may not read the interactive profile that added ~/.local/bin.
    // Run POSIX syntax in /bin/sh regardless of the remote account's login shell.
    private val cli = RemoteCli(
        variable = "hc_bin",
        program = "hc",
        homeCandidates = listOf(".local/bin/hc"),
        absoluteCandidates = emptyList(),
        notFound = "Herdr Core (hc) not found on PATH or in ~/.local/bin.",
    )

    internal fun listCommand(): RemoteCommand = ShellCommand.exec(cli, listOf("ls", "--json"))
    internal fun attachCommand(address: String): RemoteCommand {
        require(address.isNotEmpty())
        // A PTY cannot carry its script on stdin, so the address is embedded in a
        // shell string a non-POSIX login shell may re-parse. Send it as octal bytes.
        val bytes = ShellCommand.octalBytes(address)
        val history = """
            pocket_addr=${'$'}(printf '%b' '$bytes')
            case "${'$'}("${'$'}hc_bin" attach --help 2>/dev/null)" in
                *--history*) exec "${'$'}hc_bin" attach --history 1000 -- "${'$'}pocket_addr" ;;
            esac
        """.trimIndent()
        return ShellCommand.script(cli, "exec \"${'$'}hc_bin\" 'attach' '--' \"${'$'}pocket_addr\"",
            prelude = history, viaStdin = false)
    }

    fun canCreate(name: String, program: String): Boolean =
        name.matches(Regex("[a-z0-9_-]{1,32}")) &&
            program.matches(Regex("[A-Za-z0-9_./+][A-Za-z0-9_./+-]{0,255}"))

    internal fun createCommand(name: String, program: String): RemoteCommand {
        require(canCreate(name, program))
        return ShellCommand.exec(cli, listOf("run", "--bg", "--json", "--no-parent", "--name", name, "--", program))
    }

    internal fun createShellCommand(name:String):RemoteCommand {
        require(canCreate(name,"sh"))
        return ShellCommand.exec(cli, listOf("run", "--bg", "--json", "--no-parent", "--name", name))
    }
}

/** Remove labels already shown on the compact card without rewriting ordinary prose. */
internal fun agentCardDescription(description:String?,workspace:String?,name:String?=null):String? {
    var text=description?.trim()?.takeIf {it.isNotEmpty()} ?: return null
    val label=workspace?.trim()?.takeIf {it.isNotEmpty()}
    val heading=name?.trim()?.takeIf {it.isNotEmpty()}
    if(text.equals(label,ignoreCase=true) || text.equals(heading,ignoreCase=true)) return null
    // Pipes and typographic bullets are structural even when an OSC title
    // omits spaces. Dashes need surrounding whitespace to preserve words.
    // Remove the trailing label first so "Name | Workspace" becomes an
    // exact duplicate of the heading, not a workspace-only description.
    agentCardSeparators.findAll(text).firstOrNull {
        text.substring(it.range.last+1).trim().equals(label,ignoreCase=true)
    }?.let { text=text.substring(0,it.range.first).trim() }
    agentCardSeparators.findAll(text).firstOrNull {
        text.substring(0,it.range.first).trim().equals(heading,ignoreCase=true)
    }?.let { text=text.substring(it.range.last+1).trim() }
    return text.takeUnless {it.isEmpty() || it.equals(label,ignoreCase=true) || it.equals(heading,ignoreCase=true)}
}

private val agentCardSeparators=Regex("[|·•]|\\s+[—–-]\\s+")

/** The profile is metadata for the exact attached terminal, never a name match. */
internal fun activeProfileRow(roster:List<CoreSession>,address:String):CoreSession? =
    roster.singleOrNull {it.state=="live" && it.address==address}

/** `remote:<32 hex>:<terminal>` from a launched remote row. Other roster keys are not this form. */
internal fun remoteSessionMachineId(address:String):String? {
    if(!address.startsWith("remote:")) return null
    val rest=address.removePrefix("remote:")
    val split=rest.indexOf(':')
    if(split<=0 || split>=rest.lastIndex) return null
    val id=rest.substring(0,split)
    return id.takeIf {it.length==32 && it.all {it in '0'..'9' || it in 'a'..'f'} && rest.substring(split+1).isNotEmpty()}
}

/**
 * Agent Details for a remote launch come from that machine's snapshot.
 * [snapshot] is the body of [agentDetailsCommand], never the local roster.
 * The returned row keeps the namespaced address so it still matches the open terminal.
 */
internal fun agentDetailsCommand(address:String,session:String?):RemoteCommand {
    val machine=remoteSessionMachineId(address)
    return if(machine!=null) TuiAgents.probeCommand(machine) else TuiAgents.listCommand(session)
}

internal fun agentDetailsRow(address:String,snapshot:String):CoreSession? {
    val machine=remoteSessionMachineId(address)
    val rows=TuiAgents.parse(snapshot)
    if(machine==null) return activeProfileRow(rows,address)
    val row=activeProfileRow(rows,address.removePrefix("remote:$machine:")) ?: return null
    return row.copy(address=address)
}

internal fun groupedLiveRoster(sessions:List<CoreSession>):Pair<List<CoreSession>, List<CoreSession>> =
    sessions.filter {it.state=="live"}.distinctBy {it.address}.partition {it.isAgent}

/** Stable display grouping; terminal routing still uses CoreSession.address and full TuiLocation. */
data class RosterPlacement(
    val workspaceId: String,
    val workspaceLabel: String?,
    val workspaceOrder: Int?,
    val tabOrder: Int?,
    val paneOrder: Int?,
    val tabLabel: String?=null,
    val paneOrdinal: Int?=null,
    val workspaceBranch: String?=null,
)

internal data class RosterWorkspace(
    val id: String,
    val label: String,
    val rows: List<CoreSession>,
    val machine: RemoteMachine?=null,
)

internal data class RosterMachineGroup(
    val machine: RemoteMachine?,
    val title: String,
    val workspaces: List<RosterWorkspace>,
)

internal fun reportedSequence(value:Any?):ULong? = (value as? Number)?.toString()?.toULongOrNull()

internal fun priorityAgentRoster(sessions:List<CoreSession>):List<CoreSession> =
    groupedLiveRoster(sessions).first.sortedWith(
        compareByDescending<CoreSession> { session ->
            // Herdr TUI status_priority: Done is idle work not yet seen by the server.
            when(session.status?.lowercase()) {
                "blocked" -> 4
                "done" -> 3
                "working" -> 2
                "idle" -> 1
                else -> 0
            }
        }.thenByDescending {it.attentionRecency},
    )

internal fun spacesRoster(sessions:List<CoreSession>):List<RosterWorkspace> {
    val workspaces=sessions.asSequence().filter {it.state=="live"}.distinctBy {it.address}
        .groupBy { session ->
            val workspace=session.rosterPlacement?.workspaceId.orEmpty()
            val machine=session.remoteMachine?.id
            if(machine==null) workspace else "remote:$machine:$workspace"
        }
    return workspaces.entries.sortedWith(
        compareBy<Map.Entry<String,List<CoreSession>>> {entry ->
            entry.value.firstOrNull()?.remoteMachine?.catalogIndex ?: -1
        }.thenBy { entry ->
            entry.value.firstNotNullOfOrNull {it.rosterPlacement?.workspaceOrder} ?: Int.MAX_VALUE
        }.thenBy {it.key.isEmpty()},
    ).map { (id,sessionsInWorkspace) ->
        val workspaceId=sessionsInWorkspace.firstOrNull()?.rosterPlacement?.workspaceId.orEmpty()
        val label=sessionsInWorkspace.firstNotNullOfOrNull {it.rosterPlacement?.workspaceLabel}
            ?: workspaceId.ifEmpty {"Unassigned"}
        val rows=sessionsInWorkspace.sortedWith(
            compareBy<CoreSession> {it.rosterPlacement?.tabOrder ?: Int.MAX_VALUE}
                .thenBy {it.rosterPlacement?.paneOrder ?: Int.MAX_VALUE},
        )
        RosterWorkspace(id,label,rows,sessionsInWorkspace.firstOrNull()?.remoteMachine)
    }
}

internal enum class SpaceStatusFilter(val status: String?) {
    ALL(null), BLOCKED("blocked"), WORKING("working"), IDLE("idle"), DONE("done"),
}

/** Same match-any-field, all query words per field rule as Herdr's Go to search. */
private class RosterQuery(query:String) {
    private val words=query.take(256).trim().lowercase().split(Regex("\\s+")).filter {it.isNotEmpty()}
    val isEmpty:Boolean get()=words.isEmpty()
    fun matches(value:String?):Boolean {
        if(isEmpty) return true
        val text=value?.lowercase() ?: return false
        return words.all {it in text}
    }
}

internal fun filteredAgentRoster(
    sessions:List<CoreSession>,query:String,filter:SpaceStatusFilter=SpaceStatusFilter.ALL,
    pinned:Set<String> = emptySet(),
):List<CoreSession> {
    val matcher=RosterQuery(query)
    val priority=priorityAgentRoster(sessions)
    val agents=if(pinned.isEmpty()) priority else priority.partition {it.address in pinned}.let {(top,rest)->top+rest}
    val status=filter.status
    if(matcher.isEmpty && status==null) return agents
    return agents.filter { row ->
        (status==null || row.status.equals(status,ignoreCase=true)) &&
            sequenceOf(row.name,row.agent,row.rosterPlacement?.workspaceLabel,row.compactDescription,row.status,
                row.remoteMachine?.label,row.remoteMachine?.host,row.remoteMachine?.let { "${it.label} ${it.host}" })
                .any(matcher::matches)
    }
}

internal fun filteredSpacesRoster(
    sessions: List<CoreSession>,
    query: String,
    filter: SpaceStatusFilter,
): List<RosterWorkspace> {
    val matcher=RosterQuery(query)
    val status=filter.status
    val groups=spacesRoster(sessions)
    if(matcher.isEmpty && status==null) return groups
    return groups.mapNotNull { group ->
        val workspaceMatch=matcher.matches(group.label) || group.rows.any {matcher.matches(it.rosterPlacement?.workspaceBranch)}
        val visible=group.rows.filter { row ->
            (status==null || row.isAgent && row.status.equals(status,ignoreCase=true)) &&
                (workspaceMatch || sequenceOf(row.rosterPlacement?.tabLabel,row.spacesName,row.name,row.spacesPath,
                    row.workingDirectory,row.agent,row.description,row.tuiLocation?.paneId,row.address,
                    row.remoteMachine?.label,row.remoteMachine?.host,
                    row.remoteMachine?.let {"${it.label} ${it.host}"}).any(matcher::matches))
        }
        group.copy(rows=visible).takeIf {visible.isNotEmpty()}
    }
}

/**
 * Spaces sections. With no saved machines this is one untitled local group.
 * Otherwise Local comes first, then each saved machine in catalog order,
 * including machines that currently have no sessions.
 */
internal fun rosterMachineGroups(
    sessions:List<CoreSession>,machines:List<RemoteMachine>,query:String,filter:SpaceStatusFilter,
):List<RosterMachineGroup> {
    val matcher=RosterQuery(query)
    val spaces=filteredSpacesRoster(sessions,query,filter)
    if(machines.isEmpty()) return listOf(RosterMachineGroup(null,"Local",spaces))
    val local=spaces.filter {it.machine==null}
    val unfiltered=matcher.isEmpty && filter==SpaceStatusFilter.ALL
    return buildList {
        if(local.isNotEmpty() || unfiltered) add(RosterMachineGroup(null,"Local",local))
        for(machine in machines) {
            val own=spaces.filter {it.machine?.id==machine.id}
            val named=matcher.matches(machine.label) || matcher.matches(machine.host) ||
                matcher.matches(machine.target) || matcher.matches("${machine.label} ${machine.host}")
            if(own.isNotEmpty() || unfiltered || (filter==SpaceStatusFilter.ALL && named)) {
                add(RosterMachineGroup(machine,machine.label,own))
            }
        }
    }
}

package dev.kaspy.herdr

import org.json.JSONObject

internal enum class AgentBackend(val label:String) {
    CORE("Herdr Core"), TUI("Herdr TUI");

    fun listCommand(session:String?=null) = if(this==CORE) CoreSessions.listCommand() else TuiAgents.listCommand(session)
    fun attachCommand(address:String,session:String?=null) = if(this==CORE) CoreSessions.attachCommand(address) else TuiAgents.attachCommand(address,session)
    fun parse(json:String) = if(this==CORE) CoreSessions.parse(json) else TuiAgents.parse(json)
    fun rememberedKey(endpoint:HostEndpoint,user:String,session:String?=null) = CoreSessions.rememberedSessionKey(endpoint,user).let {
        if(this==CORE) it else "tui:${session ?: ""}:$it"
    }
    fun listFailure(exit:Int?, stderr:ByteArray):String {
        if(this==CORE) return if(exit==127) "Could not run hc on this host. Check PATH or ~/.local/bin/hc for this SSH user."
            else "Core list command failed (exit ${exit ?: "unknown"}). Check hc installation."
        val details=stderr.toString(Charsets.UTF_8)
        return when {
            exit==127 -> "Herdr TUI was not found. Use the SSH account that runs herdr."
            "server_not_running" in details || "no running herdr server" in details.lowercase() ->
                "No Herdr TUI server is running for this SSH account. Open herdr there first."
            "protocol_mismatch" in details -> "The Herdr TUI CLI and its running server use different versions."
            else -> "Could not list Herdr TUI agents (exit ${exit ?: "unknown"}). Make sure herdr agent list works over SSH."
        }
    }
}

/** Read-only official Herdr JSON roster. Neither listing route starts a server or agent. */
internal object TuiAgents {
    private val terminalId=Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")
    private val cli = RemoteCli(
        variable = "herdr_bin",
        program = "herdr",
        homeCandidates = listOf(".local/bin/herdr", ".cargo/bin/herdr", ".nix-profile/bin/herdr"),
        absoluteCandidates = listOf("/run/current-system/sw/bin/herdr"),
        notFound = "Herdr TUI not found for this SSH account.",
    )

    // The frame matcher only proves that a repaint arrived; it is not a capability
    // check. This runs in the attach shell itself, so it costs no extra SSH channel
    // and also covers an attach on a fresh transport before any roster was read.
    private val minimumVersion = """
        pocket_version=${'$'}("${'$'}herdr_bin" --version 2>/dev/null) || pocket_version=
        pocket_version=${'$'}{pocket_version#herdr }
        pocket_version=${'$'}{pocket_version%%[-+]*}
        pocket_ok=no
        case "${'$'}pocket_version" in
            ''|.*|*.|*..*|*.*.*.*|*[!0-9.]*) ;;
            *.*.*)
                pocket_major=${'$'}{pocket_version%%.*}
                pocket_tail=${'$'}{pocket_version#*.}
                pocket_minor=${'$'}{pocket_tail%%.*}
                pocket_patch=${'$'}{pocket_tail#*.}
                if [ "${'$'}pocket_major" -gt 0 ] ||
                    { [ "${'$'}pocket_major" -eq 0 ] && [ "${'$'}pocket_minor" -gt 9 ]; } ||
                    { [ "${'$'}pocket_major" -eq 0 ] && [ "${'$'}pocket_minor" -eq 9 ] &&
                        [ "${'$'}pocket_patch" -ge 5 ]; }; then
                    pocket_ok=yes
                fi ;;
        esac
        if [ "${'$'}pocket_ok" = no ]; then
            printf '%s\n' 'HERDR_POCKET_UNSUPPORTED_DIRECT_ATTACH' >&2
            exit 78
        fi
    """.trimIndent()

    fun parseSession(value:String):String? = value.trim().takeIf {
        it.matches(Regex("[A-Za-z0-9._-]{1,64}")) && it!="." && it!=".." && !it.startsWith('-')
    }

    fun listCommand(session:String?=null):String {
        val scoped=sessionSelector(session)
        fun call(vararg args:String)=ShellCommand.call(cli,args.toList(),scoped)
        val snapshot=call("api","snapshot")
        val agents=call("agent","list")
        val panes=call("pane","list")
        val tabs=call("tab","list")
        val workspaces=call("workspace","list")
        // The machine catalog is client-global. --machine cannot be combined with --session.
        val machineList=ShellCommand.call(cli,listOf("machine","list","--json"))
        val roster="""
            umask 077
            # The Herdr binary is already resolved. Utilities stay on the
            # standard paths even when the account's PATH cannot see them.
            PATH="/usr/bin:/bin${'$'}{PATH:+:${'$'}PATH}"
            pocket_base="${'$'}{HOME:-/tmp}"
            pocket_local="${'$'}pocket_base/.herdr-pocket-local.${'$'}${'$'}"
            pocket_list="${'$'}pocket_base/.herdr-pocket-machines.${'$'}${'$'}"
            trap 'rm -f "${'$'}pocket_local" "${'$'}pocket_list"; [ -n "${'$'}{pocket_dir:-}" ] && rm -rf "${'$'}pocket_dir"' EXIT
            if $snapshot > "${'$'}pocket_local" 2>/dev/null && [ -s "${'$'}pocket_local" ]; then
                ${remoteRoster(machineList)}
            fi
            pocket_agents=${'$'}($agents) || exit ${'$'}?
            pocket_panes=${'$'}($panes 2>/dev/null) || pocket_panes=null
            pocket_tabs=${'$'}($tabs 2>/dev/null) || pocket_tabs=null
            pocket_workspaces=${'$'}($workspaces 2>/dev/null) || pocket_workspaces=null
            printf '{"pocket_legacy":true,"agent_list":%s,"pane_list":%s,"tab_list":%s,"workspace_list":%s}\n' \
                "${'$'}pocket_agents" "${'$'}{pocket_panes:-null}" "${'$'}{pocket_tabs:-null}" "${'$'}{pocket_workspaces:-null}"
        """.trimIndent()
        return ShellCommand.script(cli,roster)
    }

    fun attachCommand(address:String,session:String?=null):String {
        require(terminalId.matches(address))
        require(!address.startsWith("remote:"))
        // Stable CLI takes the non-option terminal ID as its first operand; it rejects "--".
        // No --takeover: the existing viewer must retain ownership.
        return resolve(listOf("terminal","attach",address),session,minimumVersion)
    }

    /**
     * Opens the saved machine's Herdr session. Herdr rejects `terminal attach`
     * through `--machine`; `--remote` is the supported way to show that machine.
     */
    fun remoteLaunchCommand(machine:RemoteMachine):String {
        require(machine.connection==RemoteConnection.ONLINE)
        require(Regex("[0-9a-f]{32}").matches(machine.id))
        require(RemoteMachines.safeTarget(machine.target))
        val session=machine.session.takeUnless {it=="default"}?.also { require(parseSession(it)==it) }
        return resolve(buildList {
            if(session!=null) { add("--session"); add(session) }
            add("--remote"); add(machine.target)
        },null)
    }

    fun machines(json:String):List<RemoteMachine> {
        if(!json.startsWith("POCKET1\n")) return emptyList()
        val roster=runCatching { RemoteMachines.unwrap(json) }.getOrNull() ?: return emptyList()
        return roster.machines.map { machine ->
            if(machine.connection!=RemoteConnection.ONLINE) machine
            else {
                val snapshot=roster.probes.firstOrNull {it.id==machine.id}?.snapshot
                if(snapshot!=null && runCatching { parseSnapshot(snapshot) }.isSuccess) machine
                else machine.copy(connection=RemoteConnection.ATTENTION)
            }
        }
    }

    fun parse(json:String):List<CoreSession> {
        if(!json.startsWith("POCKET1\n")) return parseSnapshot(json)
        val roster=checkNotNull(RemoteMachines.unwrap(json))
        val local=parseSnapshot(roster.local)
        val remote=roster.probes.flatMap { probe ->
            if(probe.status!="ok" || probe.snapshot.isNullOrEmpty()) return@flatMap emptyList()
            val machine=roster.machines.firstOrNull {it.id==probe.id && it.connection==RemoteConnection.ONLINE}
                ?: return@flatMap emptyList()
            val sessions=runCatching { parseSnapshot(probe.snapshot) }.getOrNull() ?: return@flatMap emptyList()
            sessions.map { it.copy(address="remote:${machine.id}:${it.address}",remoteMachine=machine) }
        }
        return local+remote
    }

    private fun parseSnapshot(json:String):List<CoreSession> {
        val root=HerdrEnvelope.parse(json)
        require(HerdrEnvelope.error(root)==null) {"Herdr TUI list failed"}
        val snapshot=HerdrEnvelope.snapshot(root)
        val legacy=HerdrEnvelope.legacyRoot(root)
        val agents = when {
            snapshot!=null -> snapshot.getJSONArray("agents")
            legacy!=null -> checkNotNull(HerdrEnvelope.result(legacy.optJSONObject("agent_list"),"agent_list")).getJSONArray("agents")
            else -> checkNotNull(HerdrEnvelope.result(root,"agent_list")).getJSONArray("agents")
        }
        val panes=snapshot?.optJSONArray("panes")
            ?: HerdrEnvelope.result(legacy?.optJSONObject("pane_list"),"pane_list")?.optJSONArray("panes")
        val labels=RosterLabels(
            panes,
            snapshot?.optJSONArray("tabs") ?: HerdrEnvelope.result(legacy?.optJSONObject("tab_list"),"tab_list")?.optJSONArray("tabs"),
            snapshot?.optJSONArray("workspaces") ?: HerdrEnvelope.result(legacy?.optJSONObject("workspace_list"),"workspace_list")?.optJSONArray("workspaces"),
        )
        require(agents.length()<=1000 && (panes?.length() ?: 0)<=4096) {"Too many Herdr TUI terminals"}
        val registeredIds=HashSet<String>()
        val roster=(0 until agents.length()).mapNotNull { i ->
            val item=agents.getJSONObject(i)
            val address=item.get("terminal_id") as? String ?: error("Invalid Herdr terminal ID")
            require(terminalId.matches(address)) {"Invalid Herdr terminal ID"}
            registeredIds.add(address)
            if(item.optBoolean("launch_pending",false)) return@mapNotNull null
            fun display(key:String,limit:Int=120):String? = displayText(item.opt(key),limit)
            val provider=display("agent")
            val runner=runnerName(provider)
            // A custom tab label wins. On an unnamed tab, combine the agent's
            // name or runner with Herdr's tab position, never a pane/workspace title.
            val location=TuiLocation.from(item,address)
            val registeredName=display("name")
            val placement=labels.placement(location)
            val name=labels.agentTitle(location,registeredName ?: runner ?: "Agent")
            val descriptions=listOf(
                display("title",480),
                display("terminal_title_stripped",480),
                display("terminal_title",480),
                displayText(item.optJSONObject("tokens")?.opt("summary"),480),
                display("display_agent",480),
            ).filterNotNull().filter { value ->
                !value.equals(name,ignoreCase=true) && !value.equals(provider,ignoreCase=true) &&
                    !value.equals(runner,ignoreCase=true)
            }
            val description=descriptions.firstOrNull()
            val compactDescription=descriptions.firstNotNullOfOrNull { value ->
                agentCardDescription(value,placement?.workspaceLabel,name)?.takeUnless {
                    it.equals(provider,ignoreCase=true) || it.equals(runner,ignoreCase=true)
                }
            }
            val path=display("cwd",1024) ?: display("foreground_cwd",1024)
            CoreSession(address,name,"live",runner.orEmpty(),display("agent_status"),description,path,location,isAgent=true,
                rosterPlacement=placement,attentionRecency=reportedSequence(item.opt("state_change_seq")),
                spacesName=name,
                spacesPath=labels.foregroundPath(location) ?: display("foreground_cwd",1024) ?: path,
                compactDescription=compactDescription,tuiAgentName=registeredName)
        }
        val terminals=(0 until (panes?.length() ?: 0)).mapNotNull { i ->
            val pane=panes?.optJSONObject(i) ?: return@mapNotNull null
            val address=(pane.opt("terminal_id") as? String)?.takeIf(terminalId::matches) ?: return@mapNotNull null
            if(address in registeredIds || pane.optBoolean("launch_pending")) return@mapNotNull null
            plainTerminal(pane, address, labels)
        }
        return (roster + terminals).distinctBy {it.address}
    }

    fun plainTerminal(location:TuiLocation):CoreSession =
        CoreSession(location.terminalId,"Terminal","live","",null,tuiLocation=location,isAgent=false)

    private fun plainTerminal(pane:JSONObject,address:String,labels:RosterLabels):CoreSession {
        val explicitName=displayText(pane.opt("label"),120)
        val label=explicitName ?: labels.parentLabel(pane) ?: "Terminal"
        val title=displayText(pane.opt("terminal_title_stripped"),480)
            ?: displayText(pane.opt("terminal_title"),480) ?: displayText(pane.opt("title"),480)
        val path=displayText(pane.opt("cwd"),1024) ?: displayText(pane.opt("foreground_cwd"),1024)
        val location=TuiLocation.from(pane,address)
        return CoreSession(address,label,"live","",null,title?.takeUnless {it.equals(label,true)},
            path,location,isAgent=false,rosterPlacement=labels.placement(location),
            spacesName=labels.spacesName(location,explicitName,null,null),
            spacesPath=labels.foregroundPath(location) ?: path)
    }

    private class RosterLabels(
        panes:org.json.JSONArray?=null,tabs:org.json.JSONArray?=null,workspaces:org.json.JSONArray?=null,
    ) {
        private val paneRows=records(panes)
        private val paneById=paneRows.uniqueBy("pane_id")
        private val tabRows=records(tabs)
        private val tabById=tabRows.uniqueBy("tab_id")
        private val workspaceRows=records(workspaces)
        private val workspaceById=workspaceRows.uniqueBy("workspace_id")

        private val workspaceOrder=workspaceRows.mapIndexedNotNull { index,row ->
            id(row,"workspace_id")?.let {it to index}
        }.toMap()
        private val paneLocations=paneRows.mapNotNull {TuiLocation.from(it)}
        // Older roster responses may omit tab.list; pane.list still walks tabs in display order.
        private val explicitTabs=tabRows.groupBy {id(it,"workspace_id")}
            .mapValues {(_,rows) -> rows.mapNotNull {id(it,"tab_id")}}
        private val inferredTabs=paneLocations.groupBy {it.workspaceId}
            .mapValues {(_,rows) -> rows.map {it.tabId}}
        private val tabOrder=(explicitTabs.keys.filterNotNull()+inferredTabs.keys).distinct().associateWith {workspace ->
            (explicitTabs[workspace].orEmpty()+inferredTabs[workspace].orEmpty()).distinct()
                .withIndex().associate {it.value to it.index}
        }
        private val paneOrder=paneLocations
            .groupBy {it.workspaceId to it.tabId}.mapValues { (_,rows) ->
                rows.distinct().mapIndexed { index,row -> row to index }.toMap()
            }

        fun placement(location:TuiLocation?):RosterPlacement? {
            location ?: return null
            return RosterPlacement(
                location.workspaceId, displayText(workspaceById[location.workspaceId]?.opt("label"),120),
                workspaceOrder[location.workspaceId], tabOrder[location.workspaceId]?.get(location.tabId),
                paneOrder[location.workspaceId to location.tabId]?.get(location),
                tabLabel(location),
                paneOrdinal(location),
                displayText(workspaceById[location.workspaceId]?.opt("branch"),120),
            )
        }

        private fun tab(location:TuiLocation):JSONObject? =
            tabById[location.tabId]?.takeIf {id(it,"workspace_id")==location.workspaceId}

        private fun reportedTabLabel(location:TuiLocation):String? = displayText(tab(location)?.opt("label"),120)

        private fun tabLabel(location:TuiLocation):String? = reportedTabLabel(location)
            ?: tabOrder[location.workspaceId]?.get(location.tabId)?.let {(it+1).toString()}

        fun agentTitle(location:TuiLocation?,agentName:String):String {
            location ?: return agentName
            val record=tab(location)
            val label=reportedTabLabel(location)
            val position=tabOrder[location.workspaceId]?.get(location.tabId)?.plus(1)?.toString()
            val custom=record?.opt("custom_label") as? Boolean
            // Stable Herdr exposes the display label and tab order, but not always
            // the custom flag. A label unequal to the positional default is custom.
            if(label!=null && (custom==true ||
                    custom==null && (label.toULongOrNull()==null || position!=null && label!=position)))
                return label
            val number=label?.takeIf {it.toULongOrNull()?.let {n -> n>0uL}==true} ?: position
            return if(number==null) agentName else "$agentName · $number"
        }

        private fun paneOrdinal(location:TuiLocation):Int? =
            paneOrder[location.workspaceId to location.tabId]?.takeIf {it.size>1}?.get(location)?.plus(1)

        private fun exactPane(location:TuiLocation):JSONObject? =
            paneById[location.paneId]?.takeIf {TuiLocation.from(it)==location}

        fun foregroundPath(location:TuiLocation?):String? =
            location?.let(::exactPane)?.let {displayText(it.opt("foreground_cwd"),1024) ?: displayText(it.opt("cwd"),1024)}

        /** v0.9.5 Go to builds presentation labels separately from agent and terminal identities. */
        fun spacesName(location:TuiLocation?,name:String?,title:String?,provider:String?):String? {
            location ?: return null
            val tabLabel=tabLabel(location)
            val namedTab=tabLabel?.takeIf {tab(location)?.optBoolean("custom_label")==true || it.toULongOrNull()==null}
            val ordinal=paneOrdinal(location)
            if(ordinal!=null) {
                val paneName=name ?: title ?: provider ?: "Terminal"
                return listOfNotNull(namedTab?.takeIf {it!=paneName},paneName,ordinal.toString()).joinToString(" · ")
            }
            return name ?: namedTab ?: title ?: tabLabel?.let { "${provider ?: "Terminal"} · $it" }
        }

        // The public TabInfo.number is an identity, not its one-based position.
        // The stable server emits tabs in layout order, and defaults to position.
        private val tabDefaultLabel=tabRows.groupBy {id(it,"workspace_id")}.values.flatMap {group ->
            group.mapIndexedNotNull {i,tab -> id(tab,"tab_id")?.let {it to (i+1).toString()}}
        }.toMap()
        private val workspaceAutomaticLabels=paneById.values.groupBy {id(it,"workspace_id")}.mapValues {(_,items) ->
            items.asSequence().flatMap {sequenceOf(it.opt("cwd"),it.opt("foreground_cwd"))}
                .mapNotNull {displayText(it,1024)}.flatMap(::pathLabels).toSet()
        }

        fun parentLabel(agent:JSONObject):String? {
            val tabId=id(agent,"tab_id")
            val workspaceId=id(agent,"workspace_id")
            if(tabId!=null && workspaceId!=null) {
                tabById[tabId]?.takeIf {id(it,"workspace_id")==workspaceId}?.let {tab ->
                    val label=displayText(tab.opt("label"),120)
                    if(label!=null && tab.opt("custom_label")!=false &&
                        (tab.opt("custom_label")==true || label!=tabDefaultLabel[tabId])) return label
                }
            }
            if(workspaceId!=null) {
                val workspace=workspaceById[workspaceId] ?: return null
                val label=displayText(workspace.opt("label"),120) ?: return null
                if(workspace.opt("custom_label")==true) return label
                if(workspace.opt("custom_label")==false || label in setOf("~","/","workspace")) return null
                // Public WorkspaceInfo doesn't distinguish a custom label from
                // the real TUI display label derived from its directory/repo.
                // Exclude recognizable auto labels; never use an agent title.
                val worktree=workspace.optJSONObject("worktree")
                val workspacePaths=sequenceOf(worktree?.opt("repo_root"),worktree?.opt("checkout_path"))
                    .mapNotNull {displayText(it,1024)}.flatMap(::pathLabels)
                if(label==displayText(worktree?.opt("repo_name"),120) ||
                    label in workspaceAutomaticLabels[workspaceId].orEmpty() || workspacePaths.any {it==label}) return null
                return label
            }
            return null
        }

        private companion object {
            fun id(value:JSONObject,key:String) = (value.opt(key) as? String)?.takeIf {it.isNotBlank()}
            fun records(array:org.json.JSONArray?):List<JSONObject> = if(array!=null && array.length()<=4096)
                (0 until array.length()).mapNotNull(array::optJSONObject) else emptyList()
            fun List<JSONObject>.uniqueBy(key:String):Map<String,JSONObject> =
                mapNotNull {row -> id(row,key)?.let {it to row}}.groupBy({it.first},{it.second})
                    .mapNotNull { (id,rows) -> rows.singleOrNull()?.let {id to it} }.toMap()
            fun pathLabels(path:String) = sequenceOf(path)+path.split('/').asSequence().filter {it.isNotEmpty()}
        }
    }

    private fun displayText(value:Any?,limit:Int) = (value as? String)?.filterNot(Char::isISOControl)
        ?.trim()?.take(limit)?.takeIf {it.isNotBlank()}

    private fun runnerName(value:String?):String? = when(value?.lowercase()) {
        null,"agent","unknown" -> null
        "codex" -> "Codex"
        "claude" -> "Claude Code"
        "opencode" -> "OpenCode"
        "copilot" -> "GitHub Copilot"
        "agy" -> "Antigravity"
        "omp" -> "OMP"
        else -> value.replaceFirstChar(Char::titlecase)
    }

    fun nameForTerminal(agents:List<CoreSession>,terminalId:String?):String? =
        agents.firstOrNull {it.address==terminalId}?.name

    fun runnerAndPath(agent:CoreSession):String? = listOfNotNull(
        agent.agent.takeIf {it.isNotBlank()},
        agent.workingDirectory?.takeIf {it.isNotBlank()},
    ).joinToString(" · ").ifEmpty {null}

    enum class Status { WORKING, BLOCKED, IDLE, DONE, UNKNOWN }

    fun status(value:String?):Status = when(value?.lowercase()) {
        "working" -> Status.WORKING
        "blocked" -> Status.BLOCKED
        "idle" -> Status.IDLE
        "done" -> Status.DONE
        else -> Status.UNKNOWN
    }

    fun attachFailure(stderr:ByteArray):String? {
        val details=stderr.toString(Charsets.UTF_8).lowercase()
        return when {
            "herdr_pocket_unsupported_direct_attach" in details ->
                "Pocket could not verify Herdr 0.9.5 or later on this host. Update Herdr there, or use the full TUI via Advanced options."
            "already has an attached client" in details || "already has a controller" in details ->
                "Another direct client controls this Herdr terminal. Disconnect it there, then retry. No takeover was attempted."
            "server_not_running" in details || "no running herdr server" in details ->
                "The Herdr TUI server is no longer running for this SSH account."
            "protocol_mismatch" in details ->
                "The Herdr TUI CLI and server versions do not match."
            "terminal attach failed:" in details && "not found" in details ->
                "That Herdr terminal is no longer available. Refresh the agent list."
            else -> null
        }
    }

    private fun remoteRoster(machineList:String):String = """
        # Keep every snapshot in a file. Dash refuses later execs once a shell
        # variable holds a few hundred kilobytes, which would drop the roster.
        ${machineList} > "${'$'}pocket_list" 2>/dev/null || :
        pocket_compact=${'$'}(tr -d '[:space:]' < "${'$'}pocket_list" 2>/dev/null || true)
        case "${'$'}pocket_compact" in
            \[?*\]) ;;
            *) cat "${'$'}pocket_local"; exit 0 ;;
        esac
        pocket_dir=${'$'}(mktemp -d 2>/dev/null) || pocket_dir=
        if [ -z "${'$'}pocket_dir" ]; then
            pocket_dir="${'$'}pocket_base/.herdr-pocket.${'$'}${'$'}"
            mkdir "${'$'}pocket_dir" 2>/dev/null || pocket_dir=
        fi
        if [ -z "${'$'}pocket_dir" ]; then
            cat "${'$'}pocket_local"; exit 0
        fi
        mv "${'$'}pocket_local" "${'$'}pocket_dir/local" && mv "${'$'}pocket_list" "${'$'}pocket_dir/machines" || {
            cat "${'$'}pocket_dir/local" 2>/dev/null || cat "${'$'}pocket_local" 2>/dev/null
            exit 0
        }
        pocket_ids=${'$'}(awk '
        BEGIN { RS = "\034" }
        {
            s = ${'$'}0
            n = length(s)
            depth = 0
            str = 0
            esc = 0
            key = ""
            buf = ""
            id = ""
            en = ""
            token = ""
            for (i = 1; i <= n; i++) {
                c = substr(s, i, 1)
                if (str) {
                    if (esc) { esc = 0; buf = buf c; continue }
                    if (c == "\\") { esc = 1; continue }
                    if (c == "\"") {
                        str = 0
                        if (key == "") key = buf
                        else {
                            if (key == "id" && length(buf) == 32 && buf ~ /^[0-9a-f]+${'$'}/) id = buf
                            key = ""
                        }
                        buf = ""
                    } else buf = buf c
                    continue
                }
                if (c == "\"") { str = 1; buf = ""; continue }
                if (c == "{") {
                    if (depth == 0) { id = ""; en = ""; token = "" }
                    depth++
                    continue
                }
                if (c == "}") {
                    if (depth == 1 && en == "true" && length(id) == 32) print id
                    depth--
                    key = ""
                    token = ""
                    continue
                }
                if (c == ":") { token = ""; continue }
                if (c == "," || c == " " || c == "\t" || c == "\n" || c == "\r") {
                    if (key == "enabled" && token != "") { en = token; token = "" }
                    if (c == ",") key = ""
                    continue
                }
                if (key == "enabled") token = token c
            }
        }' "${'$'}pocket_dir/machines")
        pocket_auth() {
            pocket_msg=${'$'}(tr '[:upper:]' '[:lower:]' < "${'$'}1" 2>/dev/null || true)
            case "${'$'}pocket_msg" in
                *"permission denied"*)
                    case "${'$'}pocket_msg" in
                        *publickey*|*keyboard-interactive*|*password*) printf '%s' auth; return ;;
                    esac ;;
            esac
            case "${'$'}pocket_msg" in
                *"signing failed"*)
                    case "${'$'}pocket_msg" in
                        *sign_and_send_pubkey*|*agent*) printf '%s' auth; return ;;
                    esac ;;
            esac
            printf '%s' error
        }
        pocket_emit() {
            wc -c < "${'$'}1" | tr -d '[:space:]'
            printf '\n'
            cat "${'$'}1"
            printf '\n'
        }
        pocket_n=0
        for pocket_id in ${'$'}pocket_ids; do
            if [ "${'$'}pocket_n" -ge 8 ]; then break; fi
            pocket_n=${'$'}((pocket_n + 1))
            (
                if command -v timeout >/dev/null 2>&1; then
                    timeout 12 "${'$'}herdr_bin" --machine "${'$'}pocket_id" api snapshot >"${'$'}pocket_dir/${'$'}pocket_id.out" 2>"${'$'}pocket_dir/${'$'}pocket_id.err"
                    pocket_code=${'$'}?
                else
                    "${'$'}herdr_bin" --machine "${'$'}pocket_id" api snapshot >"${'$'}pocket_dir/${'$'}pocket_id.out" 2>"${'$'}pocket_dir/${'$'}pocket_id.err" &
                    pocket_pid=${'$'}!
                    pocket_waited=0
                    while kill -0 "${'$'}pocket_pid" 2>/dev/null; do
                        if [ "${'$'}pocket_waited" -ge 12 ]; then
                            kill "${'$'}pocket_pid" 2>/dev/null
                            wait "${'$'}pocket_pid" 2>/dev/null
                            pocket_code=124
                            break
                        fi
                        sleep 1
                        pocket_waited=${'$'}((pocket_waited + 1))
                    done
                    if [ "${'$'}{pocket_code:-}" != 124 ]; then
                        wait "${'$'}pocket_pid"
                        pocket_code=${'$'}?
                    fi
                fi
                if [ "${'$'}pocket_code" -eq 0 ] && [ -s "${'$'}pocket_dir/${'$'}pocket_id.out" ]; then
                    printf '%s' ok > "${'$'}pocket_dir/${'$'}pocket_id.status"
                else
                    pocket_auth "${'$'}pocket_dir/${'$'}pocket_id.err" > "${'$'}pocket_dir/${'$'}pocket_id.status"
                fi
            ) &
        done
        wait
        # Stay under the 1 MiB non-PTY cap. A snapshot that does not fit is omitted,
        # so that machine is unchecked and the local roster still parses.
        pocket_cap=1046528
        pocket_used=${'$'}(( $(wc -c < "${'$'}pocket_dir/local" | tr -d '[:space:]') + $(wc -c < "${'$'}pocket_dir/machines" | tr -d '[:space:]') + 512 ))
        if [ "${'$'}pocket_used" -gt "${'$'}pocket_cap" ]; then
            cat "${'$'}pocket_dir/local"
            exit 0
        fi
        pocket_keep=
        pocket_kept=0
        pocket_seen=0
        for pocket_id in ${'$'}pocket_ids; do
            if [ "${'$'}pocket_seen" -ge 8 ]; then break; fi
            pocket_seen=${'$'}((pocket_seen + 1))
            pocket_status=${'$'}(cat "${'$'}pocket_dir/${'$'}pocket_id.status" 2>/dev/null || printf '%s' error)
            case "${'$'}pocket_status" in
                ok|auth|error) ;;
                *) pocket_status=error ;;
            esac
            if [ "${'$'}pocket_status" = ok ]; then
                pocket_size=${'$'}(wc -c < "${'$'}pocket_dir/${'$'}pocket_id.out" | tr -d '[:space:]')
            else
                pocket_size=0
            fi
            pocket_need=${'$'}((pocket_size + 96))
            if [ "${'$'}((pocket_used + pocket_need))" -gt "${'$'}pocket_cap" ]; then
                continue
            fi
            pocket_used=${'$'}((pocket_used + pocket_need))
            printf '%s\n' "${'$'}pocket_status" > "${'$'}pocket_dir/${'$'}pocket_id.keep"
            pocket_keep="${'$'}pocket_keep ${'$'}pocket_id"
            pocket_kept=${'$'}((pocket_kept + 1))
        done
        printf '%s\n' POCKET1
        pocket_emit "${'$'}pocket_dir/local"
        pocket_emit "${'$'}pocket_dir/machines"
        printf '%s\n' "${'$'}pocket_kept"
        for pocket_id in ${'$'}pocket_keep; do
            pocket_status=${'$'}(cat "${'$'}pocket_dir/${'$'}pocket_id.keep")
            printf '%s\n' "${'$'}pocket_id"
            printf '%s\n' "${'$'}pocket_status"
            if [ "${'$'}pocket_status" = ok ]; then
                pocket_emit "${'$'}pocket_dir/${'$'}pocket_id.out"
            else
                printf '0\n\n'
            fi
        done
        exit 0
    """.trimIndent()

    private fun sessionSelector(session:String?):String? {
        session?.let { require(parseSession(it)==it) }
        return session
    }

    internal fun resolve(argv:List<String>,session:String?,check:String?=null):String =
        ShellCommand.exec(cli,argv,sessionSelector(session),check)
}

/** Workspace headers use the verified Herdr ID, never the display label or unassigned group. */
internal fun rosterWorkspaceTerminalDestination(
    workspaceId:String,backend:AgentBackend?,choices:List<TuiWorkspaceChoice>,
):TuiWorkspaceChoice? = if(workspaceId.isBlank() || backend!=AgentBackend.TUI) null
    else choices.singleOrNull {it.id==workspaceId}

internal fun agentRosterCreationBackend(
    rosterVisible:Boolean,transportConnected:Boolean,coldRoster:Boolean,
    listedBackend:AgentBackend?,terminalBackend:AgentBackend?,
):AgentBackend? = if(!rosterVisible || !transportConnected) null
    else if(coldRoster) listedBackend else terminalBackend

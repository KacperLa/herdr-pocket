package dev.kaspy.herdr

import org.json.JSONObject

data class TuiLocation(val terminalId:String,val paneId:String,val tabId:String,val workspaceId:String) {
    internal companion object {
        private val safeId=Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")

        fun from(value:JSONObject,expectedTerminal:String?=null):TuiLocation? {
            fun field(key:String)=(value.opt(key) as? String)?.takeIf(safeId::matches)
            val terminal=field("terminal_id") ?: return null
            if(expectedTerminal!=null && terminal!=expectedTerminal) return null
            return TuiLocation(terminal,field("pane_id") ?: return null,field("tab_id") ?: return null,
                field("workspace_id") ?: return null)
        }

        fun requireSafe(value:String):String = value.also {require(safeId.matches(it))}
    }
}

internal data class TuiWorkspaceChoice(val id:String,val label:String)

/** Only structured Herdr operations. Display text and terminal identity are never used as shell syntax. */
internal object TuiMutations {
    enum class Runner(val cli:String,val label:String) {
        CODEX("codex","Codex"), CLAUDE("claude","Claude Code"),
        OPENCODE("opencode","OpenCode"), GEMINI("gemini","Gemini")
    }

    enum class RenameTarget(val displayName:String) {
        TAB("Tab"), AGENT("Agent"), PANE("Pane")
    }

    fun canRenameTarget(label:String,target:RenameTarget)=
        if(target==RenameTarget.AGENT) canStart(label) else canRename(label)

    fun inspectTarget(location:TuiLocation,target:RenameTarget,session:String?) =
        inspectRenameTarget(location,target==RenameTarget.AGENT,session)

    fun renameTarget(location:TuiLocation,target:RenameTarget,label:String,session:String?):RemoteCommand {
        require(canRenameTarget(label,target))
        return when(target) {
            RenameTarget.TAB -> TuiAgents.resolve(listOf("tab","rename",checkedId(location.tabId),label),session)
            RenameTarget.AGENT -> renameSelection(location,true,label,session)
            RenameTarget.PANE -> renamePane(location,label,session)
        }
    }

    fun confirmsTarget(json:String,location:TuiLocation,target:RenameTarget,expectedLabel:String?=null):Boolean {
        // Before writing a tab label, verify that the selected live pane is still in that exact tab.
        if(target!=RenameTarget.TAB || expectedLabel==null)
            return confirmsRenameTarget(json,location,target==RenameTarget.AGENT,expectedLabel)
        return runCatching {
            val tab=result(json,"tab_info")?.optJSONObject("tab") ?: return false
            tab.opt("tab_id")==location.tabId && tab.opt("workspace_id")==location.workspaceId &&
                tab.opt("label")==expectedLabel
        }.getOrDefault(false)
    }

    private val slug=Regex("[a-z][a-z0-9_-]{0,31}")

    fun canStart(name:String)=slug.matches(name)
    fun canRename(label:String)=label.length in 1..100 && label==label.trim() &&
        !label.startsWith('-') && label.none(Char::isISOControl)

    fun inspectPane(location:TuiLocation,session:String?):RemoteCommand =
        TuiAgents.resolve(listOf("pane","get",checkedId(location.paneId)),session)

    fun renamePane(location:TuiLocation,label:String,session:String?):RemoteCommand {
        require(canRename(label))
        return TuiAgents.resolve(listOf("pane","rename",checkedId(location.paneId),label),session)
    }

    fun confirmsPane(json:String,location:TuiLocation,expectedLabel:String?=null):Boolean = runCatching {
        val pane=result(json,"pane_info")?.optJSONObject("pane") ?: return false
        TuiLocation.from(pane,location.terminalId)==location &&
            (expectedLabel==null || pane.opt("label")==expectedLabel)
    }.getOrDefault(false)

    fun canRenameSelection(label:String,isAgent:Boolean)=if(isAgent) canStart(label) else canRename(label)

    fun inspectRenameTarget(location:TuiLocation,isAgent:Boolean,session:String?):RemoteCommand =
        if(isAgent) TuiAgents.resolve(listOf("agent","get",checkedId(location.paneId)),session) else inspectPane(location,session)

    fun renameSelection(location:TuiLocation,isAgent:Boolean,label:String,session:String?):RemoteCommand {
        if(!isAgent) return renamePane(location,label,session)
        require(canRenameSelection(label,true))
        return TuiAgents.resolve(listOf("agent","rename",checkedId(location.paneId),label),session)
    }

    fun confirmsRenameTarget(json:String,location:TuiLocation,isAgent:Boolean,expectedLabel:String?=null):Boolean {
        if(!isAgent) return confirmsPane(json,location,expectedLabel)
        return runCatching {
            val agent=result(json,"agent_info")?.optJSONObject("agent") ?: return false
            TuiLocation.from(agent,location.terminalId)==location && !agent.optBoolean("launch_pending") &&
                (expectedLabel==null || agent.opt("name")==expectedLabel)
        }.getOrDefault(false)
    }

    fun renameRejection(vararg responses:String):String? {
        val codes=responses.mapNotNull { json ->
            runCatching { HerdrEnvelope.error(HerdrEnvelope.parse(json))?.code }.getOrNull()
        }
        return when {
            "agent_name_taken" in codes -> "That agent name is already in use in Herdr."
            "agent_launch_pending" in codes -> "This agent is still starting. Try again when it is ready."
            "agent_not_found" in codes || "pane_not_found" in codes || "tab_not_found" in codes ->
                "The target is no longer available. Refresh before renaming."
            "invalid_agent_name" in codes -> "Herdr rejected the agent name. Use 1–32 lowercase letters, digits, hyphens or underscores, starting with a letter."
            else -> null
        }
    }

    fun createTab(workspaceId:String,name:String,session:String?):RemoteCommand {
        require(canStart(name))
        return TuiAgents.resolve(listOf("tab","create","--workspace",checkedId(workspaceId),"--label",name,"--no-focus"),session)
    }

    fun createShellWorkspace(session:String?):RemoteCommand =
        TuiAgents.resolve(listOf("workspace","create","--no-focus"),session)

    fun createShellTab(workspaceId:String,session:String?):RemoteCommand =
        TuiAgents.resolve(listOf("tab","create","--workspace",checkedId(workspaceId),"--no-focus"),session)

    fun workspaceChoices(json:String):List<TuiWorkspaceChoice> = runCatching {
        val rows=HerdrEnvelope.snapshot(HerdrEnvelope.parse(json))?.optJSONArray("workspaces")
            ?: return emptyList()
        require(rows.length()<=4096)
        (0 until rows.length()).mapNotNull { i ->
            val row=rows.optJSONObject(i) ?: return@mapNotNull null
            val id=(row.opt("workspace_id") as? String)?.let {
                runCatching {TuiLocation.requireSafe(it)}.getOrNull()
            } ?: return@mapNotNull null
            val label=(row.opt("label") as? String)?.filterNot(Char::isISOControl)?.trim()?.take(120)
            TuiWorkspaceChoice(id,label?.ifBlank {id} ?: id)
        }.groupBy {it.id}.values.mapNotNull {it.singleOrNull()}
    }.getOrDefault(emptyList())

    fun newShellPane(json:String,workspaceId:String?):TuiLocation? = runCatching {
        val created=result(json,if(workspaceId==null) "workspace_created" else "tab_created") ?: return null
        val workspace=workspaceId ?: created.optJSONObject("workspace")?.opt("workspace_id") ?: return null
        val tab=created.optJSONObject("tab") ?: return null
        val pane=created.optJSONObject("root_pane") ?: return null
        val location=TuiLocation.from(pane) ?: return null
        location.takeIf {workspace==it.workspaceId &&
            tab.opt("workspace_id")==it.workspaceId && tab.opt("tab_id")==it.tabId}
    }.getOrNull()

    fun startAgent(name:String,runner:Runner,pane:TuiLocation,session:String?):RemoteCommand {
        require(canStart(name))
        return TuiAgents.resolve(listOf("agent","start",name,"--kind",runner.cli,"--pane",checkedId(pane.paneId),
            "--timeout","18000"),session)
    }

    fun confirmsStart(json:String,pane:TuiLocation,name:String):Boolean = runCatching {
        val agent=result(json,"agent_started")?.optJSONObject("agent") ?: return false
        TuiLocation.from(agent,pane.terminalId)==pane && agent.opt("name")==name
    }.getOrDefault(false)

    private fun checkedId(id:String)=TuiLocation.requireSafe(id)
    private fun result(json:String,type:String)=runCatching {
        HerdrEnvelope.result(HerdrEnvelope.parse(json),type)
    }.getOrNull()
}

/** A new local shell can reuse a pane, tab, or workspace id that also exists on a saved machine. */
internal fun conflictsWithLocalShell(row:CoreSession,fresh:TuiLocation,newWorkspace:Boolean):Boolean {
    if(row.remoteMachine!=null) return false
    val place=row.tuiLocation
    return row.address==fresh.terminalId || place?.paneId==fresh.paneId ||
        (newWorkspace && place?.workspaceId==fresh.workspaceId) || place?.tabId==fresh.tabId
}

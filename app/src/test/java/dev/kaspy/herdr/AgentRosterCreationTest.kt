package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class AgentRosterCreationTest {
    @Test fun connectedColdRosterDoesNotNeedAPreviousTerminal() {
        val backend=agentRosterCreationBackend(true,true,true,AgentBackend.TUI,null)
        assertEquals(AgentBackend.TUI,backend)
    }

    @Test fun nativeChatHidesRosterActionAndBackRestoresItWithoutOpeningATerminal() {
        for(visible in listOf(false,true)) {
            val backend=agentRosterCreationBackend(visible,true,true,AgentBackend.TUI,null)
            assertEquals(visible,backend!=null)
        }
    }

    @Test fun disconnectedOrUnverifiedRosterCannotUseStaleBackend() {
        assertNull(agentRosterCreationBackend(true,false,true,AgentBackend.TUI,null))
        assertNull(agentRosterCreationBackend(true,true,true,null,AgentBackend.TUI))
    }

    @Test fun attachedCoreKeepsExistingCreationPath() {
        val backend=agentRosterCreationBackend(true,true,false,null,AgentBackend.CORE)
        assertEquals(AgentBackend.CORE,backend)
    }
    @Test fun workspaceTerminalTargetsTheIdEvenWhenTitlesMatch() {
        val left=TuiWorkspaceChoice("w1","Project")
        val right=TuiWorkspaceChoice("w2","Project")
        val choices=listOf(left,right)
        assertEquals(left,rosterWorkspaceTerminalDestination("w1",AgentBackend.TUI,choices))
        assertEquals(right,rosterWorkspaceTerminalDestination("w2",AgentBackend.TUI,choices))
        assertNull(rosterWorkspaceTerminalDestination("Project",AgentBackend.TUI,choices))
        assertNull(rosterWorkspaceTerminalDestination("",AgentBackend.TUI,choices))
        assertNull(rosterWorkspaceTerminalDestination("w2",AgentBackend.TUI,listOf(left)))
    }

    @Test fun workspaceShortcutNeedsAVerifiedHerdrCreationRoute() {
        val choices=listOf(TuiWorkspaceChoice("w1","Project"))
        assertNull(rosterWorkspaceTerminalDestination("w1",null,choices))
        assertNull(rosterWorkspaceTerminalDestination("w1",AgentBackend.CORE,choices))
    }
}

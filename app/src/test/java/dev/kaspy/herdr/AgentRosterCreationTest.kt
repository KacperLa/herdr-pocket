package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class AgentRosterCreationTest {
    @Test fun connectedColdRosterDoesNotNeedAPreviousTerminal() {
        val backend=agentRosterCreationBackend(true,true,true,AgentBackend.TUI,null)
        assertEquals(AgentBackend.TUI,backend)
        assertTrue(canCreateFromAgentRoster(backend,true))
        assertFalse(canCreateFromAgentRoster(backend,false))
    }

    @Test fun nativeChatHidesRosterActionAndBackRestoresItWithoutOpeningATerminal() {
        for(visible in listOf(false,true)) {
            val backend=agentRosterCreationBackend(visible,true,true,AgentBackend.TUI,null)
            assertEquals(visible,canCreateFromAgentRoster(backend,true))
        }
    }

    @Test fun disconnectedOrUnverifiedRosterCannotUseStaleBackend() {
        assertNull(agentRosterCreationBackend(true,false,true,AgentBackend.TUI,null))
        assertNull(agentRosterCreationBackend(true,true,true,null,AgentBackend.TUI))
        assertFalse(canCreateFromAgentRoster(null,true))
    }

    @Test fun attachedCoreKeepsExistingCreationPath() {
        val backend=agentRosterCreationBackend(true,true,false,null,AgentBackend.CORE)
        assertEquals(AgentBackend.CORE,backend)
        assertTrue(canCreateFromAgentRoster(backend,false))
    }
}

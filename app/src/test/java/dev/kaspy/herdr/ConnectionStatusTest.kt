package dev.kaspy.herdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionStatusTest {
    private val notice=ConnectionStatus.Idle.copy(message="Connection lost.")

    @Test fun noticesNeverCountAsConnected() {
        assertFalse(notice.isDisconnected)
        assertFalse(rosterReachable(pickerVisible=true,status=notice))
        assertFalse(agentsSwitchable(address="agent",busy=true,status=notice))
        assertFalse(hostsManageable(busy=true,status=notice))
    }

    @Test fun terminalAllowsHostManagementWhileBusy() {
        assertTrue(hostsManageable(busy=true,status=ConnectionStatus.Terminal))
        assertFalse(hostsManageable(busy=true,status=ConnectionStatus.Roster))
        assertFalse(hostsManageable(busy=true,status=ConnectionStatus.Idle))
    }

    @Test fun rosterRequiresThePicker() {
        assertTrue(rosterReachable(pickerVisible=true,status=ConnectionStatus.Roster))
        assertFalse(rosterReachable(pickerVisible=false,status=ConnectionStatus.Roster))
    }

    @Test fun agentSwitchingRequiresTerminalBusyAndAddress() {
        assertTrue(agentsSwitchable(address="agent",busy=true,status=ConnectionStatus.Terminal))
        assertFalse(agentsSwitchable(address=null,busy=true,status=ConnectionStatus.Terminal))
        assertFalse(agentsSwitchable(address="agent",busy=false,status=ConnectionStatus.Terminal))
        assertFalse(agentsSwitchable(address="agent",busy=true,status=ConnectionStatus.Roster))
    }

    @Test fun onlyBareIdleIsDisconnected() {
        assertTrue(ConnectionStatus.Idle.isDisconnected)
        assertFalse(notice.isDisconnected)
        assertFalse(ConnectionStatus.Roster.isDisconnected)
        assertFalse(ConnectionStatus.Terminal.isDisconnected)
    }

    @Test fun textPrefersTheNotice() {
        assertEquals("Connection lost.",notice.text)
        assertEquals("Disconnected",ConnectionStatus.Idle.text)
        assertEquals("Connected · SSH",ConnectionStatus.Roster.text)
        assertEquals("Connected · SSH PTY",ConnectionStatus.Terminal.text)
    }
}

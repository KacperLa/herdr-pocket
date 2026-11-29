package dev.kaspy.herdr

/** The only states control flow branches on; every other outcome is a notice on the idle state. */
internal enum class ConnectionState { IDLE, ROSTER, TERMINAL }

internal data class ConnectionStatus(val state:ConnectionState,val message:String?=null) {
    val text:String get()=message ?: when(state) {
        ConnectionState.IDLE -> "Disconnected"
        ConnectionState.ROSTER -> "Connected · SSH"
        ConnectionState.TERMINAL -> "Connected · SSH PTY"
    }
    /** No transport, no PTY, and no message to report. */
    val isDisconnected:Boolean get()=state==ConnectionState.IDLE && message==null
    companion object {
        val Idle=ConnectionStatus(ConnectionState.IDLE)
        val Roster=ConnectionStatus(ConnectionState.ROSTER)
        val Terminal=ConnectionStatus(ConnectionState.TERMINAL)
    }
}

internal fun hostsManageable(busy:Boolean,status:ConnectionStatus)=
    !busy || status.state==ConnectionState.TERMINAL

internal fun rosterReachable(pickerVisible:Boolean,status:ConnectionStatus)=
    pickerVisible && status.state==ConnectionState.ROSTER

internal fun agentsSwitchable(address:String?,busy:Boolean,status:ConnectionStatus)=
    address!=null && busy && status.state==ConnectionState.TERMINAL

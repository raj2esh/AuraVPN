package app.auravpn.domain

sealed interface ConnEvent {
    data object UserConnect : ConnEvent
    data object PermissionRequired : ConnEvent
    data object PermissionGranted : ConnEvent
    data object PermissionDenied : ConnEvent
    /** Session allocated and config built; about to start the tunnel. */
    data object SessionReady : ConnEvent
    /** The tunnel interface was established by the backend (this alone does NOT mean connected). */
    data object TunnelUp : ConnEvent
    /** A WireGuard handshake with the server completed. */
    data object HandshakeConfirmed : ConnEvent
    /** End-to-end connectivity through the tunnel was verified. */
    data class Verified(val nowEpochMs: Long) : ConnEvent
    data class Failure(val error: VpnError, val willRetry: Boolean, val attempt: Int = 1) : ConnEvent
    data class NetworkLost(val reason: String = "Network lost") : ConnEvent
    data class NetworkChanged(val reason: String = "Network changed") : ConnEvent
    data class RetryAttempt(val attempt: Int, val reason: String) : ConnEvent
    data object UserDisconnect : ConnEvent
    data object TunnelDown : ConnEvent
    data class GaveUp(val error: VpnError) : ConnEvent
}

/**
 * Pure reducer. The key safety property: [ConnectionState.Connected] can only be entered from
 * Connecting(VERIFYING), i.e. after the tunnel came up, a WireGuard handshake happened and traffic was verified.
 * Anything else that claims "connected" is ignored.
 */
object ConnectionStateMachine {
    fun reduce(s: ConnectionState, e: ConnEvent): ConnectionState = when (e) {
        ConnEvent.UserConnect -> if (s is ConnectionState.Disconnected || s is ConnectionState.Error) ConnectionState.Preparing else s
        ConnEvent.PermissionRequired -> if (s is ConnectionState.Preparing) ConnectionState.AwaitingPermission else s
        ConnEvent.PermissionGranted -> if (s is ConnectionState.AwaitingPermission) ConnectionState.Preparing else s
        ConnEvent.PermissionDenied -> if (s is ConnectionState.AwaitingPermission) ConnectionState.Error(VpnError.PermissionDenied) else s
        ConnEvent.SessionReady -> when (s) {
            is ConnectionState.Preparing, is ConnectionState.Reconnecting -> ConnectionState.Connecting(ConnectPhase.STARTING_TUNNEL)
            else -> s
        }
        ConnEvent.TunnelUp -> if (s is ConnectionState.Connecting && s.phase == ConnectPhase.STARTING_TUNNEL) ConnectionState.Connecting(ConnectPhase.WAITING_FOR_HANDSHAKE) else s
        ConnEvent.HandshakeConfirmed -> if (s is ConnectionState.Connecting && s.phase == ConnectPhase.WAITING_FOR_HANDSHAKE) ConnectionState.Connecting(ConnectPhase.VERIFYING) else s
        is ConnEvent.Verified -> if (s is ConnectionState.Connecting && s.phase == ConnectPhase.VERIFYING) ConnectionState.Connected(e.nowEpochMs) else s
        is ConnEvent.Failure -> when (s) {
            is ConnectionState.Disconnected, is ConnectionState.Disconnecting, is ConnectionState.Error -> s
            else -> if (e.willRetry) ConnectionState.Reconnecting(e.attempt, e.error.title) else ConnectionState.Error(e.error)
        }
        is ConnEvent.NetworkLost -> if (s is ConnectionState.Connected || s is ConnectionState.Connecting) ConnectionState.Reconnecting(0, e.reason) else s
        is ConnEvent.NetworkChanged -> if (s is ConnectionState.Connected) ConnectionState.Reconnecting(0, e.reason) else s
        is ConnEvent.RetryAttempt -> if (s is ConnectionState.Reconnecting) ConnectionState.Reconnecting(e.attempt, e.reason) else s
        ConnEvent.UserDisconnect -> if (s is ConnectionState.Disconnected || s is ConnectionState.Disconnecting) s else ConnectionState.Disconnecting
        ConnEvent.TunnelDown -> if (s is ConnectionState.Error) s else ConnectionState.Disconnected
        is ConnEvent.GaveUp -> if (s is ConnectionState.Disconnected || s is ConnectionState.Disconnecting) s else ConnectionState.Error(e.error)
    }

    /** True when it is honest to show "Connected" and when the UI may claim protection. */
    fun isProtected(s: ConnectionState) = s is ConnectionState.Connected
}

package app.auravpn.domain

/** A location returned by the backend. Nothing here is invented client-side. */
data class Server(
    val id: String, val name: String, val countryCode: String, val country: String, val city: String,
    val status: String, val loadPercent: Int, val available: Boolean, val supportsIpv6: Boolean,
    val endpointHost: String, val probeUrl: String?,
)

/** Everything the tunnel needs for one allocated session (secrets such as the private key are held elsewhere). */
data class TunnelParams(
    val serverPublicKey: String, val endpointHost: String, val endpointPort: Int,
    val addressV4: String, val addressV6: String?, val dns: List<String>, val mtu: Int, val keepalive: Int,
    /** URL fetched THROUGH the tunnel to prove traffic flows; null = the control plane's whoami. */
    val verifyUrl: String? = null,
)

data class SessionInfo(
    val sessionId: String, val token: String, val expiresAtEpochSec: Long, val renewAfterEpochSec: Long,
    val server: Server, val tunnel: TunnelParams,
)

enum class ConnectPhase { STARTING_TUNNEL, WAITING_FOR_HANDSHAKE, VERIFYING }

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Preparing : ConnectionState
    data object AwaitingPermission : ConnectionState
    data class Connecting(val phase: ConnectPhase) : ConnectionState
    data class Connected(val sinceEpochMs: Long) : ConnectionState
    data class Reconnecting(val attempt: Int, val reason: String) : ConnectionState
    data object Disconnecting : ConnectionState
    data class Error(val error: VpnError) : ConnectionState
}

/** Honest, user-facing failure reasons. [retryable] drives the reconnect policy. */
sealed class VpnError(val title: String, val detail: String, val retryable: Boolean) {
    data object PermissionDenied : VpnError("VPN permission denied", "Android needs your permission to create a VPN connection. Nothing was connected.", false)
    data object NetworkUnavailable : VpnError("No internet connection", "Check your Wi-Fi or mobile data and try again.", true)
    data object BackendUnreachable : VpnError("Can't reach AuraVPN", "Your device has a network connection, but the AuraVPN service did not answer. It may be down or unreachable from this network. Try again in a moment.", true)
    data object InsecureConnection : VpnError("Secure connection failed", "The service's certificate could not be verified, so the app stopped. This can happen on a hostile network.", false)
    data object MalformedResponse : VpnError("Unexpected response", "The service sent something the app could not understand.", true)
    data object NoServersAvailable : VpnError("No servers available", "Every location is full or in maintenance right now. Free capacity is limited, please try again later.", true)
    data object ServerUnavailable : VpnError("Server unavailable", "That location is not available. Choose another one.", false)
    data object ProvisioningFailed : VpnError("Server couldn't accept the connection", "Try another location.", true)
    data class RateLimited(val retryAfterSeconds: Long) : VpnError("Too many attempts", "Please wait ${retryAfterSeconds}s before trying again.", true)
    data object AuthFailed : VpnError("Session rejected", "The service no longer recognises this session.", false)
    data object SessionExpired : VpnError("Session ended", "Your session expired or was revoked. Reconnecting will create a new one.", true)
    data object ConfigInvalid : VpnError("Invalid configuration", "The connection settings were rejected, so nothing was connected.", false)
    data class TunnelStartFailed(val reason: String) : VpnError("Couldn't start the tunnel", reason, true)
    data object HandshakeTimeout : VpnError("Server didn't respond", "The tunnel started but the server never answered, so you are NOT protected. Try another location or network.", true)
    data object NoRouteThroughTunnel : VpnError("Tunnel has no connectivity", "The tunnel is up but traffic is not getting through, so the connection was stopped.", true)
    data object DevModeNotConfigured : VpnError("Not configured", "This build has no AuraVPN server configured.", false)
}

data class Speed(val downBytesPerSec: Long, val upBytesPerSec: Long)

data class SessionRecord(
    val id: String, val serverLabel: String, val startedAtEpochMs: Long, val durationSec: Long,
    val rxBytes: Long, val txBytes: Long, val endReason: String,
)

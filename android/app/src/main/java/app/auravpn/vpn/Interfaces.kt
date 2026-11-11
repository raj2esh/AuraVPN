package app.auravpn.vpn

import app.auravpn.domain.*
import com.wireguard.config.Config
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

data class TunnelStats(val rx: Long, val tx: Long, val latestHandshakeMs: Long)

class TunnelException(val error: VpnError) : Exception(error.title)

/** Abstraction over the WireGuard backend so the connection logic can be tested without a device. */
interface TunnelBackend {
    /** Brings the interface up. Returning only means Android created the VPN interface, NOT that the server answered. */
    suspend fun up(config: Config)
    suspend fun down()
    /** Cumulative counters and the last handshake time (epoch ms, 0 = never), or null when no tunnel exists. */
    fun stats(): TunnelStats?
}

data class Allocated(val session: SessionInfo, val privateKey: String)

interface SessionGateway {
    suspend fun servers(): Result<List<Server>>
    suspend fun allocate(serverId: String?): Result<Allocated>
    suspend fun renew(a: Allocated): Result<Allocated>
    suspend fun release(a: Allocated)
    suspend fun whoami(): Result<String>
    fun restore(): Allocated?
    fun forget()
}

fun interface PermissionGate { fun needsPermission(): Boolean }

sealed interface NetworkEvent { data object Lost : NetworkEvent; data object Changed : NetworkEvent; data object Available : NetworkEvent }

interface NetworkState {
    val available: StateFlow<Boolean>
    val events: Flow<NetworkEvent>
}

/** Proves traffic flows THROUGH the tunnel (a handshake alone is not enough). */
interface ConnectivityVerifier { suspend fun verify(url: String?): Result<String?> }

interface HistoryRecorder { suspend fun add(r: SessionRecord) }

data class LiveStats(val rx: Long = 0, val tx: Long = 0, val speed: Speed? = null, val lastHandshakeMs: Long = 0)

sealed interface IpCheck {
    data object Unknown : IpCheck
    data class Verified(val before: String?, val after: String?) : IpCheck {
        val changed get() = before != null && after != null && before != after
    }
}

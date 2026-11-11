package app.auravpn.vpn

import app.auravpn.data.api.VpnException
import app.auravpn.domain.*
import com.wireguard.crypto.KeyPair

/** Used when no control plane URL was configured at build time. Never fabricates servers or sessions. */
object UnconfiguredGateway : SessionGateway {
    private val err = VpnException(VpnError.DevModeNotConfigured)
    override suspend fun servers() = Result.failure<List<Server>>(err)
    override suspend fun allocate(serverId: String?) = Result.failure<Allocated>(err)
    override suspend fun renew(a: Allocated) = Result.failure<Allocated>(err)
    override suspend fun release(a: Allocated) {}
    override suspend fun whoami() = Result.failure<String>(err)
    override fun restore(): Allocated? = null
    override fun forget() {}
}

/**
 * DEBUG BUILDS ONLY, and only when no API URL is configured. It lists ONE clearly labelled development endpoint that
 * points at 192.0.2.1 (RFC 5737 TEST-NET-1, guaranteed unroutable). It exists to exercise the real VpnService, consent,
 * foreground-service and failure paths on a device. It cannot make the app look connected: "Connected" requires a real
 * WireGuard handshake, which this endpoint can never produce.
 */
class DevTestGateway : SessionGateway {
    private val server = Server("dev-unreachable", "DEV MODE", "ZZ", "Test endpoint, not a real VPN server", "DEV MODE", "ACTIVE", 0, true, false, "192.0.2.1", null)
    override suspend fun servers() = Result.success(listOf(server))
    override suspend fun allocate(serverId: String?): Result<Allocated> {
        val kp = KeyPair()
        val tunnel = TunnelParams(KeyPair().publicKey.toBase64(), "192.0.2.1", 51820, "10.255.0.2/32", null, listOf("10.255.0.1"), 1280, 25)
        return Result.success(Allocated(SessionInfo("dev-session", "dev-token", 2_000_000_000, 1_999_999_000, server, tunnel), kp.privateKey.toBase64()))
    }
    override suspend fun renew(a: Allocated) = Result.success(a)
    override suspend fun release(a: Allocated) {}
    override suspend fun whoami() = Result.failure<String>(VpnException(VpnError.BackendUnreachable))
    override fun restore(): Allocated? = null
    override fun forget() {}
}

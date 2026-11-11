package app.auravpn.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import app.auravpn.BuildConfig
import app.auravpn.data.api.*
import app.auravpn.data.security.SessionVault
import app.auravpn.data.security.StoredSession
import app.auravpn.domain.*
import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** WireGuard via the official tunnel library (embedded wireguard-go running behind Android's VpnService). */
class GoTunnelBackend(context: Context) : TunnelBackend {
    private val backend = GoBackend(context.applicationContext)
    private val tunnel = object : Tunnel {
        override fun getName() = "aura0"
        override fun onStateChange(newState: Tunnel.State) {}
    }

    override suspend fun up(config: Config) = withContext(Dispatchers.IO) {
        try { backend.setState(tunnel, Tunnel.State.UP, config); Unit }
        catch (e: BackendException) { throw TunnelException(when (e.reason) {
            BackendException.Reason.VPN_NOT_AUTHORIZED -> VpnError.PermissionDenied
            BackendException.Reason.DNS_RESOLUTION_FAILURE -> VpnError.TunnelStartFailed("The server address could not be resolved.")
            else -> VpnError.TunnelStartFailed(e.reason.toString())
        }) }
        catch (e: Exception) { throw TunnelException(VpnError.TunnelStartFailed(e.javaClass.simpleName)) }
    }

    override suspend fun down() = withContext(Dispatchers.IO) { runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }; Unit }

    override fun stats(): TunnelStats? = try {
        if (backend.getState(tunnel) != Tunnel.State.UP) null else {
            val s = backend.getStatistics(tunnel)
            val hs = s.peers().maxOfOrNull { s.peer(it)?.latestHandshakeEpochMillis() ?: 0L } ?: 0L
            TunnelStats(s.totalRx(), s.totalTx(), hs)
        }
    } catch (e: Exception) { null }
}

class AndroidPermissionGate(private val context: Context) : PermissionGate {
    override fun needsPermission() = VpnService.prepare(context) != null
}

/** Pure bookkeeping of which usable (validated, non-VPN) network is the best one; emits only meaningful changes. */
class BestNetworkTracker {
    enum class Kind { WIFI, CELLULAR, OTHER }
    data class Net(val id: Long, val kind: Kind, val validated: Boolean)
    private val nets = LinkedHashMap<Long, Net>()
    // Any non-VPN network that offers INTERNET can carry the tunnel (captive/unvalidated Wi-Fi still reaches our server);
    // a validated one is simply preferred.
    private fun best(): Net? = nets.values.minWithOrNull(compareBy<Net> { !it.validated }.thenBy { it.kind.ordinal }.thenBy { it.id })

    private fun apply(change: () -> Unit): NetworkEvent? {
        val before = best(); change(); val after = best()
        return when {
            before == null && after != null -> NetworkEvent.Available
            before != null && after == null -> NetworkEvent.Lost
            before != null && after != null && before.id != after.id -> NetworkEvent.Changed
            else -> null
        }
    }
    fun update(n: Net): NetworkEvent? = apply { nets[n.id] = n }
    fun lost(id: Long): NetworkEvent? = apply { nets.remove(id) }
    fun hasNetwork() = best() != null
}

class AndroidNetworkMonitor(context: Context) : NetworkState {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val tracker = BestNetworkTracker()
    private val _available = MutableStateFlow(false)
    override val available: StateFlow<Boolean> = _available.asStateFlow()
    private val _events = MutableSharedFlow<NetworkEvent>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: Flow<NetworkEvent> = _events.asSharedFlow()

    @Suppress("DEPRECATION")
    private fun seedFromExistingNetworks() {
        // Don't start as "offline" until a callback happens to fire: read what is already connected.
        cm.allNetworks.forEach { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@forEach
            if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                tracker.update(BestNetworkTracker.Net(n.networkHandle,
                    when { c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> BestNetworkTracker.Kind.WIFI; c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> BestNetworkTracker.Kind.CELLULAR; else -> BestNetworkTracker.Kind.OTHER },
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)))
            }
        }
        _available.value = tracker.hasNetwork()
    }

    init {
        seedFromExistingNetworks()
        // Non-VPN networks only: our own tunnel must never be mistaken for the "real" network.
        val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
            private fun info(n: Network, c: NetworkCapabilities) = BestNetworkTracker.Net(
                n.networkHandle, when { c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> BestNetworkTracker.Kind.WIFI; c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> BestNetworkTracker.Kind.CELLULAR; else -> BestNetworkTracker.Kind.OTHER },
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            private fun emit(e: NetworkEvent?) { _available.value = tracker.hasNetwork(); e?.let { _events.tryEmit(it) } }
            override fun onCapabilitiesChanged(network: Network, c: NetworkCapabilities) = emit(tracker.update(info(network, c)))
            override fun onLost(network: Network) = emit(tracker.lost(network.networkHandle))
        })
    }
}

/** Fetches a URL with a brand-new client/connection so the request cannot reuse a socket bound to the pre-VPN network. */
class OkHttpVerifier(private val baseUrl: String) : ConnectivityVerifier {
    override suspend fun verify(url: String?): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            val c = OkHttpClient.Builder().connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS)).retryOnConnectionFailure(false)
                .connectTimeout(6, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).callTimeout(9, TimeUnit.SECONDS).build()
            val target = url ?: (baseUrl.trimEnd('/') + "/api/v1/whoami")
            c.newCall(Request.Builder().url(target).header("Cache-Control", "no-store").build()).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code}")
                val body = r.body?.string().orEmpty()
                runCatching { ApiFactory.json.decodeFromString<IpDto>(body).ip }.getOrNull()
            }
        }
    }
}

/** Latency = median of three GETs to the node's own probe URL. Servers without one honestly report "unavailable". */
class LatencyProber(private val http: OkHttpClient) {
    suspend fun measure(servers: List<Server>): Map<String, Int?> = withContext(Dispatchers.IO) {
        servers.map { s ->
            s.id to s.probeUrl?.let { url ->
                runCatching {
                    val samples = (1..3).mapNotNull {
                        val t0 = System.nanoTime()
                        runCatching { http.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build()).execute().use { r -> if (r.isSuccessful || r.code == 204) ((System.nanoTime() - t0) / 1_000_000).toInt() else null } }.getOrNull()
                    }.sorted()
                    samples.getOrNull(samples.size / 2)
                }.getOrNull()
            }
        }.toMap()
    }
}

/** Allocation / renewal / release against the control plane, with per-connection WireGuard keys kept only in the vault. */
class BackendSessionGateway(private val client: BackendClient, private val vault: SessionVault) : SessionGateway {
    override suspend fun servers() = client.servers()
    override suspend fun whoami() = client.whoami()

    override suspend fun allocate(serverId: String?): Result<Allocated> {
        val kp = KeyPair() // fresh key per connection: sessions cannot be linked by key
        val priv = kp.privateKey.toBase64()
        return client.allocate(kp.publicKey.toBase64(), serverId).map { r ->
            vault.save(StoredSession(priv, r)); toAllocated(priv, r)
        }
    }

    private fun toAllocated(priv: String, r: AllocateResponseDto) = Allocated(
        SessionInfo(r.sessionId, r.sessionToken, r.expiresAt, r.renewAfter, r.server.toDomain(), r.tunnel.toDomain()), priv)

    override suspend fun renew(a: Allocated): Result<Allocated> = client.renew(a.session.sessionId, a.session.token).map { r ->
        val updated = a.copy(session = a.session.copy(expiresAtEpochSec = r.expiresAt, renewAfterEpochSec = r.renewAfter))
        vault.load()?.let { vault.save(it.copy(response = it.response.copy(expiresAt = r.expiresAt, renewAfter = r.renewAfter))) }
        updated
    }

    override suspend fun release(a: Allocated) { client.release(a.session.sessionId, a.session.token) }
    override fun restore(): Allocated? = vault.load()?.let { toAllocated(it.privateKey, it.response) }
    override fun forget() = vault.clear()
}

package app.auravpn.vpn

import app.auravpn.data.api.VpnException
import app.auravpn.data.local.AppSettings
import app.auravpn.domain.*
import com.wireguard.config.Config
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VpnManagerTest {
    private val server = Server("de-fra-1", "Frankfurt", "DE", "Germany", "Frankfurt", "ACTIVE", 10, true, false, "h", null)
    private val serverKey = KeyPair().publicKey.toBase64()
    private fun session(id: String = "s1", ttl: Long = 900) = SessionInfo(id, "tok-$id", 10_000 + ttl, 10_000 + ttl / 3, server, TunnelParams(serverKey, "vpn.example.net", 51820, "10.66.1.2/32", null, listOf("10.66.1.1"), 1280, 25))

    class FakeTunnel(private val clock: () -> Long) : TunnelBackend {
        var handshakeDelayMs: Long? = 1_000       // null = server never answers
        var failUp: VpnError? = null
        var upCalls = 0; var downCalls = 0; var upAt = 0L; var up = false
        var rx = 0L; var tx = 0L
        override suspend fun up(config: Config) { upCalls++; failUp?.let { throw TunnelException(it) }; up = true; upAt = clock() }
        override suspend fun down() { downCalls++; up = false }
        override fun stats(): TunnelStats? = if (!up) null else TunnelStats(rx, tx, handshakeDelayMs?.let { d ->
            val elapsed = clock() - upAt
            if (elapsed >= d) clock() - ((elapsed - d) % 100_000) else 0L   // WireGuard re-handshakes roughly every 2 minutes
        } ?: 0L)
    }

    class FakeGateway : SessionGateway {
        val allocations = ArrayDeque<Result<Allocated>>(); var allocCalls = 0; var released = mutableListOf<String>(); var forgot = 0; var renewCalls = 0
        var renewResult: (Allocated) -> Result<Allocated> = { Result.success(it) }; var whoami: Result<String> = Result.success("203.0.113.9")
        var stored: Allocated? = null
        override suspend fun servers() = Result.success(emptyList<Server>())
        override suspend fun allocate(serverId: String?): Result<Allocated> { allocCalls++; return allocations.removeFirstOrNull() ?: Result.failure(VpnException(VpnError.NoServersAvailable)) }
        override suspend fun renew(a: Allocated): Result<Allocated> { renewCalls++; return renewResult(a) }
        override suspend fun release(a: Allocated) { released += a.session.sessionId }
        override suspend fun whoami() = whoami
        override fun restore() = stored
        override fun forget() { forgot++ }
    }

    class FakeNet(initial: Boolean = true) : NetworkState {
        override val available = MutableStateFlow(initial)
        val ev = MutableSharedFlow<NetworkEvent>(extraBufferCapacity = 8)
        override val events: Flow<NetworkEvent> = ev
    }

    class FakeVerifier : ConnectivityVerifier { var ok = true; var calls = 0; var ip: String? = "198.51.100.7"
        override suspend fun verify(url: String?) = if (ok) Result.success(ip) else Result.failure<String?>(java.io.IOException("no route")).also { calls++ }.also { calls-- }.also { calls++ } }
    class FakeHistory : HistoryRecorder { val records = mutableListOf<SessionRecord>(); override suspend fun add(r: SessionRecord) { records += r } }

    private class Rig(scope: TestScope, auto: Boolean = true, permission: Boolean = false, netUp: Boolean = true) {
        val clock = { 1_000_000L + scope.testScheduler.currentTime }
        val tunnel = FakeTunnel(clock); val gateway = FakeGateway(); val net = FakeNet(netUp); val verifier = FakeVerifier(); val history = FakeHistory()
        var needsPermission = permission
        val states = mutableListOf<ConnectionState>()
        val vm = VpnManager(scope.backgroundScope, tunnel, gateway, PermissionGate { needsPermission }, net, verifier, history, { AppSettings(autoReconnect = auto) },
            clock = clock, policy = ReconnectPolicy(random = kotlin.random.Random(1)), handshakeTimeoutMs = 5_000, pollMs = 250, idleTickMs = 1_000)
        init { scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { vm.state.collect { if (states.lastOrNull() != it) states += it } } }
        fun alloc(id: String = "s1") = Allocated(SessionInfo(id, "tok-$id", 1900, 1300, Server("de-fra-1", "Frankfurt", "DE", "Germany", "Frankfurt", "ACTIVE", 10, true, false, "h", null), TunnelParams(KeyPair().publicKey.toBase64(), "vpn.example.net", 51820, "10.66.1.2/32", null, listOf("10.66.1.1"), 1280, 25)), KeyPair().privateKey.toBase64())
    }

    @Test fun connectsOnlyAfterHandshakeAndVerification() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect("de-fra-1")
        advanceTimeBy(500)
        assertTrue("tunnel up but no handshake yet must NOT be connected: ${r.vm.state.value}", r.vm.state.value is ConnectionState.Connecting)
        advanceTimeBy(2_000)
        assertTrue(r.vm.state.value is ConnectionState.Connected)
        val phases = r.states.filterIsInstance<ConnectionState.Connecting>().map { it.phase }
        assertEquals(listOf(ConnectPhase.STARTING_TUNNEL, ConnectPhase.WAITING_FOR_HANDSHAKE, ConnectPhase.VERIFYING), phases)
        assertEquals(IpCheck.Verified("203.0.113.9", "198.51.100.7"), r.vm.ip.value); assertTrue((r.vm.ip.value as IpCheck.Verified).changed)
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun noHandshakeMeansNeverConnectedAndTunnelIsTornDown() = runTest {
        val r = Rig(this, auto = false); r.tunnel.handshakeDelayMs = null; r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(60_000)
        assertEquals(ConnectionState.Error(VpnError.HandshakeTimeout), r.vm.state.value)
        assertTrue(r.states.none { it is ConnectionState.Connected })
        assertFalse(r.tunnel.up); assertEquals(listOf("s1"), r.gateway.released); assertTrue(r.gateway.forgot >= 1)
    }

    @Test fun verificationFailureMeansNotConnected() = runTest {
        val r = Rig(this, auto = false); r.verifier.ok = false; r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(30_000)
        assertEquals(ConnectionState.Error(VpnError.NoRouteThroughTunnel), r.vm.state.value); assertTrue(r.states.none { it is ConnectionState.Connected }); assertFalse(r.tunnel.up)
    }

    @Test fun permissionDeniedNeverTouchesTheBackend() = runTest {
        val r = Rig(this, permission = true)
        r.vm.connect(null); runCurrent()
        assertEquals(ConnectionState.AwaitingPermission, r.vm.state.value)
        r.vm.onPermissionResult(false); advanceTimeBy(10_000)
        assertEquals(ConnectionState.Error(VpnError.PermissionDenied), r.vm.state.value); assertEquals(0, r.gateway.allocCalls); assertEquals(0, r.tunnel.upCalls)
    }

    @Test fun permissionGrantedContinues() = runTest {
        val r = Rig(this, permission = true); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); runCurrent(); r.needsPermission = false; r.vm.onPermissionResult(true); advanceTimeBy(5_000)
        assertTrue(r.vm.state.value is ConnectionState.Connected); r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun userDisconnectCleansEverythingAndRecordsHistory() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc("s9"))
        r.vm.connect(null); advanceTimeBy(5_000); assertTrue(r.vm.state.value is ConnectionState.Connected)
        r.tunnel.rx = 5000; r.tunnel.tx = 1000; advanceTimeBy(3_000)
        assertEquals(5000, r.vm.live.value.rx)
        r.vm.disconnect(); advanceTimeBy(10_000)
        assertEquals(ConnectionState.Disconnected, r.vm.state.value); assertFalse(r.tunnel.up)
        assertEquals(listOf("s9"), r.gateway.released); assertTrue(r.gateway.forgot >= 1); assertNull(r.vm.session.value)
        val h = r.history.records.single(); assertEquals("s9", h.id); assertEquals("Frankfurt, Germany", h.serverLabel); assertEquals(5000, h.rxBytes); assertTrue(h.durationSec >= 3)
        assertEquals(LiveStats(), r.vm.live.value)
    }

    @Test fun disconnectWhileConnectingStopsEverything() = runTest {
        val r = Rig(this); r.tunnel.handshakeDelayMs = null; r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(1_000); r.vm.disconnect(); advanceTimeBy(10_000)
        assertEquals(ConnectionState.Disconnected, r.vm.state.value); assertFalse(r.tunnel.up); assertEquals(listOf("s1"), r.gateway.released)
        advanceTimeBy(120_000); assertEquals(1, r.gateway.allocCalls) // no zombie retries
    }

    @Test fun networkLossThenReturnReconnectsWithSameSession() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(5_000); assertTrue(r.vm.state.value is ConnectionState.Connected)
        r.net.available.value = false; r.net.ev.emit(NetworkEvent.Lost); advanceTimeBy(2_000)
        assertTrue(r.vm.state.value is ConnectionState.Reconnecting); assertFalse(r.tunnel.up)           // down while offline: no pretending
        advanceTimeBy(120_000); assertTrue(r.vm.state.value is ConnectionState.Reconnecting)             // waits without polling
        assertEquals(1, r.tunnel.upCalls)
        r.net.available.value = true; r.net.ev.emit(NetworkEvent.Available); advanceTimeBy(6_000)
        assertTrue(r.vm.state.value is ConnectionState.Connected); assertEquals(1, r.gateway.allocCalls); assertEquals(2, r.tunnel.upCalls); assertTrue(r.gateway.released.isEmpty())
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun wifiToMobileChangeRebindsTunnel() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(5_000)
        r.net.ev.emit(NetworkEvent.Changed); advanceTimeBy(6_000)
        assertTrue(r.vm.state.value is ConnectionState.Connected); assertEquals(2, r.tunnel.upCalls); assertTrue(r.tunnel.downCalls >= 1); assertEquals(1, r.gateway.allocCalls)
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun rejectedRenewalStartsFreshSession() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc("old")); r.gateway.allocations += Result.success(r.alloc("new"))
        r.gateway.renewResult = { Result.failure(VpnException(VpnError.SessionExpired)) }
        r.vm.connect(null); advanceTimeBy(5_000); assertTrue(r.vm.state.value is ConnectionState.Connected)
        advanceTimeBy(400_000)   // past renewInMs (= (1900-1300)/2 = 300 s)
        assertEquals(2, r.gateway.allocCalls); assertTrue("old" in r.gateway.released); assertEquals("new", r.vm.session.value!!.sessionId)
        assertTrue(r.vm.state.value is ConnectionState.Connected)
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun renewalHappensAtServerDerivedInterval() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(5_000)
        advanceTimeBy(290_000); assertEquals(0, r.gateway.renewCalls); advanceTimeBy(20_000); assertEquals(1, r.gateway.renewCalls)
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun transientBackendFailureDuringRenewKeepsTunnel() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc()); r.gateway.renewResult = { Result.failure(VpnException(VpnError.BackendUnreachable)) }
        r.vm.connect(null); advanceTimeBy(5_000); advanceTimeBy(320_000)
        assertTrue(r.vm.state.value is ConnectionState.Connected); assertTrue(r.tunnel.up); assertTrue(r.gateway.renewCalls >= 1)
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun allocationFailureRetriesWithBackoffThenGivesUp() = runTest {
        val r = Rig(this)   // no allocations queued: every attempt = NO_CAPACITY
        r.vm.connect(null); advanceTimeBy(1_000_000)
        assertEquals(ConnectionState.Error(VpnError.NoServersAvailable), r.vm.state.value)
        assertEquals(7, r.gateway.allocCalls)   // first try + 6 retries, then stops: no retry storm
        assertEquals(0, r.tunnel.upCalls)
    }

    @Test fun automaticSelectionFallsBackToAnyServerButExplicitChoiceDoesNot() = runTest {
        val auto = Rig(this); auto.gateway.allocations += Result.failure(VpnException(VpnError.ServerUnavailable)); auto.gateway.allocations += Result.success(auto.alloc("other"))
        auto.vm.connect("chosen", fallbackToAnyServer = true); advanceTimeBy(10_000)
        assertTrue(auto.vm.state.value is ConnectionState.Connected); assertEquals(2, auto.gateway.allocCalls); auto.vm.disconnect(); advanceTimeBy(10_000)
        val explicit = Rig(this); explicit.gateway.allocations += Result.failure(VpnException(VpnError.ServerUnavailable)); explicit.gateway.allocations += Result.success(explicit.alloc("other"))
        explicit.vm.connect("chosen", fallbackToAnyServer = false); advanceTimeBy(10_000)
        assertEquals(ConnectionState.Error(VpnError.ServerUnavailable), explicit.vm.state.value); assertEquals(1, explicit.gateway.allocCalls)
    }

    @Test fun nonRetryableFailureStopsImmediately() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.failure(VpnException(VpnError.InsecureConnection))
        r.vm.connect(null); advanceTimeBy(10_000)
        assertEquals(ConnectionState.Error(VpnError.InsecureConnection), r.vm.state.value); assertEquals(1, r.gateway.allocCalls)
    }

    @Test fun offlineAtStartWaitsForNetworkWithoutPolling() = runTest {
        val r = Rig(this, netUp = false); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(300_000)
        assertEquals(0, r.gateway.allocCalls); assertTrue(r.vm.state.value is ConnectionState.Reconnecting)
        r.net.available.value = true; advanceTimeBy(10_000)
        assertTrue(r.vm.state.value is ConnectionState.Connected); r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun tunnelDyingUnexpectedlyIsDetectedAndRecovered() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc("a")); r.gateway.allocations += Result.success(r.alloc("b"))
        r.vm.connect(null); advanceTimeBy(5_000); assertTrue(r.vm.state.value is ConnectionState.Connected)
        r.tunnel.up = false   // e.g. the system revoked the VPN / process death of the backend
        advanceTimeBy(30_000)
        val afterConnected = r.states.dropWhile { it !is ConnectionState.Connected }.drop(1)
        assertTrue("must leave Connected when the tunnel dies: ${r.states}", afterConnected.firstOrNull() is ConnectionState.Reconnecting)
        assertTrue(r.vm.state.value is ConnectionState.Connected); assertEquals("b", r.vm.session.value!!.sessionId); assertEquals(2, r.gateway.allocCalls); assertTrue("a" in r.gateway.released)   // a failed session is replaced (the node may have forgotten the peer)
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun deadTunnelIsDetectedByTheLivenessProbeEvenWithAFreshHandshake() = runTest {
        val r = Rig(this); (1..8).forEach { r.gateway.allocations += Result.success(r.alloc("s$it")) }   // each retry uses a fresh session
        r.vm.connect(null); advanceTimeBy(5_000); assertTrue(r.vm.state.value is ConnectionState.Connected)
        r.verifier.ok = false                       // server stopped answering; the handshake timestamp still looks recent
        advanceTimeBy(100_000)
        val after = r.states.dropWhile { it !is ConnectionState.Connected }.drop(1)
        assertTrue("must leave Connected: ${r.states}", after.firstOrNull() is ConnectionState.Reconnecting)
        assertFalse(ConnectionStateMachine.isProtected(r.vm.state.value))
        r.verifier.ok = true; advanceTimeBy(60_000)
        assertTrue("recovers once the server answers again: ${r.vm.state.value}", r.vm.state.value is ConnectionState.Connected)
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun singleProbeBlipDoesNotDropAHealthyTunnel() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(5_000)
        r.verifier.ok = false; advanceTimeBy(50_000); r.verifier.ok = true; advanceTimeBy(120_000)
        assertTrue(r.states.drop(1).none { it is ConnectionState.Reconnecting }); assertTrue(r.vm.state.value is ConnectionState.Connected)
        r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun staleSessionFromDeadProcessIsReleasedOnStartup() = runTest {
        val r = Rig(this); r.gateway.stored = r.alloc("ghost")
        r.vm.recoverStaleSession()
        assertEquals(listOf("ghost"), r.gateway.released); assertTrue(r.gateway.forgot >= 1); assertEquals(ConnectionState.Disconnected, r.vm.state.value)
    }

    @Test fun secondConnectWhileBusyIsIgnored() = runTest {
        val r = Rig(this); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); r.vm.connect(null); r.vm.connect(null); advanceTimeBy(5_000)
        assertEquals(1, r.gateway.allocCalls); r.vm.disconnect(); advanceTimeBy(10_000)
    }

    @Test fun tunnelStartFailureIsSurfacedAndNotConnected() = runTest {
        val r = Rig(this, auto = false); r.tunnel.failUp = VpnError.TunnelStartFailed("boom"); r.gateway.allocations += Result.success(r.alloc())
        r.vm.connect(null); advanceTimeBy(5_000)
        assertEquals(ConnectionState.Error(VpnError.TunnelStartFailed("boom")), r.vm.state.value); assertEquals(listOf("s1"), r.gateway.released)
    }

    @Test fun badConfigFromServerIsRejectedBeforeTheTunnelStarts() = runTest {
        val r = Rig(this); val bad = r.alloc().let { it.copy(session = it.session.copy(tunnel = it.session.tunnel.copy(dns = listOf("dns.example")))) }
        r.gateway.allocations += Result.success(bad)
        r.vm.connect(null); advanceTimeBy(10_000)
        assertEquals(ConnectionState.Error(VpnError.ConfigInvalid), r.vm.state.value); assertEquals(0, r.tunnel.upCalls)
    }
}

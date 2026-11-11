package app.auravpn.domain

import app.auravpn.vpn.BestNetworkTracker
import app.auravpn.vpn.BestNetworkTracker.Kind
import app.auravpn.vpn.BestNetworkTracker.Net
import app.auravpn.vpn.NetworkEvent
import com.wireguard.crypto.KeyPair
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class ConnectionStateMachineTest {
    private fun run(vararg e: ConnEvent) = e.fold<ConnEvent, ConnectionState>(ConnectionState.Disconnected) { s, ev -> ConnectionStateMachine.reduce(s, ev) }
    private val fullPath = arrayOf(ConnEvent.UserConnect, ConnEvent.SessionReady, ConnEvent.TunnelUp, ConnEvent.HandshakeConfirmed, ConnEvent.Verified(123))

    @Test fun happyPathReachesConnectedOnlyAfterEveryStep() {
        var s: ConnectionState = ConnectionState.Disconnected
        val seen = fullPath.map { s = ConnectionStateMachine.reduce(s, it); s }
        assertEquals(ConnectionState.Preparing, seen[0])
        assertEquals(ConnectionState.Connecting(ConnectPhase.STARTING_TUNNEL), seen[1])
        assertEquals(ConnectionState.Connecting(ConnectPhase.WAITING_FOR_HANDSHAKE), seen[2])
        assertEquals(ConnectionState.Connecting(ConnectPhase.VERIFYING), seen[3])
        assertEquals(ConnectionState.Connected(123), seen[4])
    }

    @Test fun cannotSkipHandshakeOrVerification() {
        assertFalse(run(ConnEvent.UserConnect, ConnEvent.SessionReady, ConnEvent.TunnelUp, ConnEvent.Verified(1)) is ConnectionState.Connected)  // no handshake
        assertFalse(run(ConnEvent.UserConnect, ConnEvent.SessionReady, ConnEvent.Verified(1)) is ConnectionState.Connected)                      // tunnel not even up
        assertFalse(run(ConnEvent.Verified(1)) is ConnectionState.Connected)
        assertEquals(ConnectionState.Connecting(ConnectPhase.STARTING_TUNNEL), run(ConnEvent.UserConnect, ConnEvent.SessionReady, ConnEvent.HandshakeConfirmed))
    }

    @Test fun fuzzConnectedIsNeverEnteredExceptFromVerifying() {
        val rnd = Random(42)
        val events = listOf<() -> ConnEvent>(
            { ConnEvent.UserConnect }, { ConnEvent.PermissionRequired }, { ConnEvent.PermissionGranted }, { ConnEvent.PermissionDenied }, { ConnEvent.SessionReady },
            { ConnEvent.TunnelUp }, { ConnEvent.HandshakeConfirmed }, { ConnEvent.Verified(rnd.nextLong()) }, { ConnEvent.Failure(VpnError.HandshakeTimeout, rnd.nextBoolean(), rnd.nextInt(1, 5)) },
            { ConnEvent.NetworkLost() }, { ConnEvent.NetworkChanged() }, { ConnEvent.RetryAttempt(rnd.nextInt(1, 5), "x") }, { ConnEvent.UserDisconnect }, { ConnEvent.TunnelDown }, { ConnEvent.GaveUp(VpnError.NetworkUnavailable) },
        )
        repeat(300) {
            var s: ConnectionState = ConnectionState.Disconnected
            repeat(200) {
                val e = events[rnd.nextInt(events.size)]()
                val n = ConnectionStateMachine.reduce(s, e)
                if (n is ConnectionState.Connected && s !is ConnectionState.Connected) {
                    assertEquals("illegal path into Connected from $s via $e", ConnectionState.Connecting(ConnectPhase.VERIFYING), s)
                    assertTrue(e is ConnEvent.Verified)
                }
                s = n
            }
        }
    }

    @Test fun userDisconnectAlwaysLeadsTowardsDisconnected() {
        for (pre in listOf(fullPath.take(1), fullPath.take(2), fullPath.take(3), fullPath.take(4), fullPath.toList())) {
            val s = pre.fold<ConnEvent, ConnectionState>(ConnectionState.Disconnected) { st, ev -> ConnectionStateMachine.reduce(st, ev) }
            val d = ConnectionStateMachine.reduce(s, ConnEvent.UserDisconnect)
            assertEquals(ConnectionState.Disconnecting, d); assertEquals(ConnectionState.Disconnected, ConnectionStateMachine.reduce(d, ConnEvent.TunnelDown))
        }
        assertEquals(ConnectionState.Disconnected, ConnectionStateMachine.reduce(ConnectionState.Disconnected, ConnEvent.UserDisconnect))
    }

    @Test fun permissionFlow() {
        assertEquals(ConnectionState.AwaitingPermission, run(ConnEvent.UserConnect, ConnEvent.PermissionRequired))
        assertEquals(ConnectionState.Preparing, run(ConnEvent.UserConnect, ConnEvent.PermissionRequired, ConnEvent.PermissionGranted))
        assertEquals(ConnectionState.Error(VpnError.PermissionDenied), run(ConnEvent.UserConnect, ConnEvent.PermissionRequired, ConnEvent.PermissionDenied))
    }

    @Test fun failuresRetryOrFail() {
        val retry = run(*fullPath, ConnEvent.Failure(VpnError.NoRouteThroughTunnel, willRetry = true, attempt = 2))
        assertEquals(ConnectionState.Reconnecting(2, VpnError.NoRouteThroughTunnel.title), retry)
        assertEquals(ConnectionState.Error(VpnError.PermissionDenied), run(ConnEvent.UserConnect, ConnEvent.Failure(VpnError.PermissionDenied, willRetry = false)))
        assertEquals(ConnectionState.Disconnected, run(ConnEvent.Failure(VpnError.NoRouteThroughTunnel, willRetry = true)))   // late failure after disconnect ignored
        assertEquals(ConnectionState.Error(VpnError.HandshakeTimeout), run(*fullPath.take(3).toTypedArray(), ConnEvent.GaveUp(VpnError.HandshakeTimeout)))
    }

    @Test fun networkEventsOnlyAffectLiveConnections() {
        assertEquals(ConnectionState.Reconnecting(0, "Network lost"), run(*fullPath, ConnEvent.NetworkLost()))
        assertEquals(ConnectionState.Reconnecting(0, "Network changed"), run(*fullPath, ConnEvent.NetworkChanged()))
        assertEquals(ConnectionState.Disconnected, run(ConnEvent.NetworkLost()))
        // after a reconnect the full path is required again
        val re = run(*fullPath, ConnEvent.NetworkChanged(), ConnEvent.SessionReady)
        assertEquals(ConnectionState.Connecting(ConnectPhase.STARTING_TUNNEL), re)
        assertFalse(ConnectionStateMachine.reduce(re, ConnEvent.Verified(1)) is ConnectionState.Connected)
    }

    @Test fun onlyConnectedIsProtected() {
        assertTrue(ConnectionStateMachine.isProtected(ConnectionState.Connected(1)))
        for (s in listOf(ConnectionState.Disconnected, ConnectionState.Preparing, ConnectionState.Connecting(ConnectPhase.VERIFYING), ConnectionState.Reconnecting(1, "x"), ConnectionState.Disconnecting, ConnectionState.Error(VpnError.HandshakeTimeout))) assertFalse(ConnectionStateMachine.isProtected(s))
    }
}

class ReconnectPolicyTest {
    private val net = ReconnectPolicy(random = Random(1))
    private fun d(e: VpnError, attempt: Int = 1, want: Boolean = true, auto: Boolean = true, online: Boolean = true) = net.decide(e, attempt, want, auto, online)

    @Test fun backoffGrowsAndIsCapped() {
        val p = ReconnectPolicy(random = Random(3))
        val ds = (1..8).map { p.backoffMs(it) }
        assertTrue(ds[0] in 1_600..2_400); assertTrue(ds[1] in 3_200..4_800); assertTrue(ds[2] in 6_400..9_600)
        assertTrue(ds.all { it <= 36_000 }); assertTrue(ds[7] >= 24_000)
        assertThrows(IllegalArgumentException::class.java) { p.backoffMs(0) }
    }

    @Test fun neverReconnectsAgainstTheUsersWish() {
        assertTrue(d(VpnError.NetworkUnavailable, want = false) is ReconnectDecision.GiveUp)
        assertTrue(d(VpnError.NetworkUnavailable, auto = false) is ReconnectDecision.GiveUp)
    }

    @Test fun nonRetryableErrorsStop() {
        for (e in listOf(VpnError.PermissionDenied, VpnError.ConfigInvalid, VpnError.AuthFailed, VpnError.InsecureConnection, VpnError.ServerUnavailable)) assertTrue(e.title, d(e) is ReconnectDecision.GiveUp)
    }

    @Test fun offlineMeansWaitNotPoll() { assertEquals(ReconnectDecision.WaitForNetwork, d(VpnError.HandshakeTimeout, online = false)) }

    @Test fun attemptCapPreventsRetryStorms() {
        assertTrue(d(VpnError.HandshakeTimeout, attempt = 6) is ReconnectDecision.RetryAfter)
        assertEquals(ReconnectDecision.GiveUp(VpnError.HandshakeTimeout), d(VpnError.HandshakeTimeout, attempt = 7))
    }

    @Test fun rateLimitHonoursRetryAfterAndExpiryRetriesQuickly() {
        assertTrue((d(VpnError.RateLimited(60)) as ReconnectDecision.RetryAfter).delayMs >= 60_000)
        assertEquals(500L, (d(VpnError.SessionExpired) as ReconnectDecision.RetryAfter).delayMs)
    }
}

class RankingAndFormatTests {
    private fun s(id: String, load: Int = 0, avail: Boolean = true, city: String = id, cc: String = "DE") = Server(id, id, cc, "Germany", city, "ACTIVE", load, avail, false, "h", null)

    @Test fun rankingPrefersAvailableThenLowLatencyAndLoad() {
        val servers = listOf(s("far", 0), s("near", 10), s("busy", 95), s("down", 0, avail = false))
        val r = ServerRanking.rank(servers, mapOf("far" to 200, "near" to 20, "busy" to 10), emptySet(), emptyList())
        assertEquals(listOf("near", "far", "busy", "down"), r.map { it.server.id })   // scores 50, 200, 295; unavailable last
        assertEquals("near", ServerRanking.recommended(r)!!.server.id)
        assertEquals("busy", ServerRanking.nearest(r)!!.server.id)                    // lowest raw latency (10 ms) among available
    }

    @Test fun neverRecommendsUnavailableServers() {
        val r = ServerRanking.rank(listOf(s("down", avail = false)), mapOf("down" to 5), emptySet(), emptyList())
        assertNull(ServerRanking.recommended(r)); assertNull(ServerRanking.nearest(r)); assertNull(ServerRanking.recommended(emptyList()))
    }

    @Test fun unknownLatencyIsNotDisqualifying() {
        val r = ServerRanking.rank(listOf(s("a"), s("b")), mapOf("a" to null, "b" to null), emptySet(), emptyList())
        assertNotNull(ServerRanking.recommended(r)); assertNull(ServerRanking.nearest(r))
    }

    @Test fun searchMatchesCountryCityAndCode() {
        val r = ServerRanking.rank(listOf(s("a", city = "Frankfurt"), s("b", city = "Berlin", cc = "DE"), Server("c", "c", "US", "United States", "New York", "ACTIVE", 0, true, false, "h", null)), emptyMap(), emptySet(), emptyList())
        assertEquals(1, ServerRanking.search(r, "frank").size); assertEquals(1, ServerRanking.search(r, "new york").size)
        assertEquals(1, ServerRanking.search(r, "us").size); assertEquals(3, ServerRanking.search(r, "  ").size); assertEquals(0, ServerRanking.search(r, "zzz").size)
        assertEquals(2, ServerRanking.search(r, "germany").size)
    }

    @Test fun favouritesAndRecentsAreFlagged() {
        val r = ServerRanking.rank(listOf(s("a"), s("b")), emptyMap(), setOf("a"), listOf("b"))
        assertTrue(r.first { it.server.id == "a" }.favorite); assertTrue(r.first { it.server.id == "b" }.recent)
    }

    @Test fun flags() { assertEquals("🇩🇪", ServerRanking.flag("DE")); assertEquals("🌐", ServerRanking.flag("xx")); assertEquals("🌐", ServerRanking.flag("DEU")) }

    @Test fun trafficMeterNeverInventsNumbers() {
        val m = TrafficMeter(alpha = 1.0)
        assertNull(m.update(1000, 500, 0))                          // first sample: nothing to compare yet
        val sp = m.update(3000, 1500, 1000)!!; assertEquals(2000, sp.downBytesPerSec); assertEquals(1000, sp.upBytesPerSec)
        assertNull(m.update(100, 100, 2000))                        // counters went backwards (new tunnel): reset, no negative speed
        assertNull(m.update(100, 100, 2000))                        // same timestamp ignored
        assertEquals(500, m.update(600, 100, 3000)!!.downBytesPerSec)
        m.reset(); assertNull(m.update(5, 5, 4000))
    }

    @Test fun trafficMeterSmooths() {
        val m = TrafficMeter(alpha = 0.5); m.update(0, 0, 0); m.update(1000, 0, 1000)
        assertEquals(500, m.update(1000, 0, 2000)!!.downBytesPerSec) // 0.5*0 + 0.5*1000
    }

    @Test fun formatting() {
        assertEquals("512 B", Format.bytes(512)); assertEquals("1.0 KB", Format.bytes(1024)); assertEquals("1.5 MB", Format.bytes(1_572_864)); assertEquals("2.00 GB", Format.bytes(2L * 1073741824))
        assertEquals("00:59", Format.duration(59)); assertEquals("1:01:01", Format.duration(3661))
    }

    @Test fun errorMapping() {
        assertEquals(VpnError.RateLimited(12), ErrorMapper.fromHttp(429, "RATE_LIMITED", 12))
        assertEquals(VpnError.RateLimited(30), ErrorMapper.fromHttp(429, null, null)); assertEquals(VpnError.RateLimited(600), ErrorMapper.fromHttp(429, null, 99999))
        assertEquals(VpnError.NoServersAvailable, ErrorMapper.fromHttp(503, "NO_CAPACITY", null)); assertEquals(VpnError.ServerUnavailable, ErrorMapper.fromHttp(409, "SERVER_UNAVAILABLE", null))
        assertEquals(VpnError.ProvisioningFailed, ErrorMapper.fromHttp(503, "PROVISIONING_FAILED", null)); assertEquals(VpnError.AuthFailed, ErrorMapper.fromHttp(401, "UNAUTHORIZED", null))
        assertEquals(VpnError.SessionExpired, ErrorMapper.fromHttp(410, "SESSION_GONE", null)); assertEquals(VpnError.ConfigInvalid, ErrorMapper.fromHttp(400, "INVALID_REQUEST", null))
        assertEquals(VpnError.BackendUnreachable, ErrorMapper.fromHttp(500, "INTERNAL", null)); assertEquals(VpnError.BackendUnreachable, ErrorMapper.fromHttp(418, null, null))
        assertEquals(VpnError.InsecureConnection, ErrorMapper.fromThrowable(javax.net.ssl.SSLHandshakeException("x")))
        // none of these prove the phone is offline: they only mean the service could not be reached
        assertEquals(VpnError.BackendUnreachable, ErrorMapper.fromThrowable(java.net.UnknownHostException()))
        assertEquals(VpnError.BackendUnreachable, ErrorMapper.fromThrowable(java.net.ConnectException("Connection refused")))
        assertEquals(VpnError.BackendUnreachable, ErrorMapper.fromThrowable(java.net.NoRouteToHostException()))
        assertEquals(VpnError.BackendUnreachable, ErrorMapper.fromThrowable(java.net.SocketTimeoutException()))
        assertEquals(VpnError.MalformedResponse, ErrorMapper.fromThrowable(kotlinx.serialization.SerializationException("x")))
        assertEquals(VpnError.BackendUnreachable, ErrorMapper.fromThrowable(java.io.IOException()))
        assertTrue(VpnError.InsecureConnection.retryable.not() && VpnError.HandshakeTimeout.retryable)
        assertTrue(VpnError.HandshakeTimeout.detail.contains("NOT protected"))
    }

    @Test fun networkTracker() {
        val t = BestNetworkTracker()
        assertEquals(NetworkEvent.Available, t.update(Net(1, Kind.CELLULAR, true)))
        assertNull(t.update(Net(1, Kind.CELLULAR, true)))                                  // no change
        assertEquals(NetworkEvent.Changed, t.update(Net(2, Kind.WIFI, true)))              // wifi preferred
        assertNull(t.lost(1))                                                              // cellular lost but wifi still best
        assertEquals(NetworkEvent.Lost, t.lost(2)); assertFalse(t.hasNetwork())
        // an unvalidated network (captive portal / campus Wi-Fi) is still usable: we must not claim "no internet"
        assertEquals(NetworkEvent.Available, t.update(Net(3, Kind.WIFI, false))); assertTrue(t.hasNetwork())
        assertNull(t.update(Net(3, Kind.WIFI, true)))
        assertNull(t.update(Net(3, Kind.WIFI, false))); assertTrue(t.hasNetwork())             // losing validation is not losing the network
        assertEquals(NetworkEvent.Changed, t.update(Net(4, Kind.CELLULAR, true)))             // validated cellular outranks unvalidated Wi-Fi
        assertEquals(NetworkEvent.Changed, t.lost(4)); assertTrue(t.hasNetwork())
    }
}

class ConfigBuilderTest {
    private val serverKey = KeyPair().publicKey.toBase64()
    private val priv = KeyPair().privateKey.toBase64()
    private fun p(dns: List<String> = listOf("10.66.1.1"), host: String = "vpn.example.net", mtu: Int = 1280, key: String = serverKey, v6: String? = null, port: Int = 51820) =
        TunnelParams(key, host, port, "10.66.1.2/32", v6, dns, mtu, 25)

    @Test fun routesAllTrafficAndBothIpFamilies() {
        val c = ConfigBuilder.build(priv, p(v6 = "fd00::2/128")).getOrThrow()
        val peer = c.peers.single()
        assertEquals(2, peer.allowedIps.size); assertTrue(peer.allowedIps.all { it.mask == 0 })
        assertEquals(setOf(java.net.Inet4Address::class.java, java.net.Inet6Address::class.java), peer.allowedIps.map { it.address.javaClass }.toSet())   // 0.0.0.0/0 AND ::/0
        assertEquals(1, c.`interface`.dnsServers.size); assertEquals("10.66.1.1", c.`interface`.dnsServers.first().hostAddress)
        assertEquals(2, c.`interface`.addresses.size); assertEquals(1280, c.`interface`.mtu.get()); assertEquals(25, peer.persistentKeepalive.get())
        assertEquals("vpn.example.net", peer.endpoint.get().host); assertEquals(51820, peer.endpoint.get().port)
    }

    @Test fun rejectsAnythingThatCouldLeakOrBreak() {
        assertTrue(ConfigBuilder.build(priv, p(dns = emptyList())).isFailure)                         // no DNS = ISP DNS leak
        assertTrue(ConfigBuilder.build(priv, p(dns = listOf("dns.google"))).isFailure)                // hostnames would resolve outside the tunnel
        assertTrue(ConfigBuilder.build(priv, p(dns = listOf("1.1.1.1; evil"))).isFailure)
        assertTrue(ConfigBuilder.build(priv, p(host = "bad host")).isFailure); assertTrue(ConfigBuilder.build(priv, p(host = "")).isFailure)
        assertTrue(ConfigBuilder.build(priv, p(port = 0)).isFailure); assertTrue(ConfigBuilder.build(priv, p(mtu = 100)).isFailure); assertTrue(ConfigBuilder.build(priv, p(mtu = 9000)).isFailure)
        assertTrue(ConfigBuilder.build(priv, p(key = "notakey")).isFailure); assertTrue(ConfigBuilder.build("bad", p()).isFailure)
        assertTrue(ConfigBuilder.build(priv, p().copy(addressV4 = "banana")).isFailure)
        assertTrue(ConfigBuilder.build(priv, p().copy(keepalive = 9999)).isFailure)
    }

    @Test fun serverCannotNarrowRoutesBecauseAllowedIpsAreIgnored() {
        // TunnelParams has no allowedIps field: the client always installs both default routes.
        assertTrue(TunnelParams::class.java.declaredFields.none { it.name.contains("allowed", true) })
    }

    @Test fun errorsDoNotEchoSecrets() {
        val e = ConfigBuilder.build(priv, p(key = "notakey")).exceptionOrNull()!!
        assertFalse((e.message ?: "").contains(priv))
    }
}

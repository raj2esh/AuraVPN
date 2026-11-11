package app.auravpn.cp

import app.auravpn.shared.*
import kotlinx.coroutines.*
import org.junit.Before
import kotlin.test.*

class ServiceTest {
    @Before fun reset() = TestDb.reset()

    private fun <T> ok(o: Outcome<T>): T = (o as? Outcome.Ok)?.value ?: fail("expected Ok but was $o")
    private fun err(o: Outcome<*>): Outcome.Err = o as? Outcome.Err ?: fail("expected Err but was $o")
    private fun run(block: suspend CoroutineScope.() -> Unit) = runBlocking { block() }

    @Test fun firstAllocationGivesConfigAndProvisionsPeer() = run {
        val e = Env(); val s = e.addServer(); val key = newKey()
        val r = ok(e.service.allocate(AllocateRequest(key)))
        assertEquals("10.66.1.2/32", r.tunnel.addressV4); assertNull(r.tunnel.addressV6)
        assertEquals(s.publicKey, r.tunnel.serverPublicKey); assertEquals("fra1.example.net", r.tunnel.endpointHost)
        assertEquals(listOf("0.0.0.0/0", "::/0"), r.tunnel.allowedIps) // IPv6 always routed into the tunnel
        assertEquals(1280, r.tunnel.mtu); assertEquals(25, r.tunnel.persistentKeepalive); assertEquals(listOf("10.66.1.1"), r.tunnel.dns)
        assertEquals(e.clock() + 900, r.expiresAt); assertEquals(e.clock() + 300, r.renewAfter)
        assertEquals(1, e.agent.added.size); assertEquals(listOf("10.66.1.2/32"), e.agent.added[0].second.allowedIps); assertEquals(key, e.agent.added[0].second.publicKey)
        assertTrue(r.sessionToken.length >= 43)
    }

    @Test fun ipv6AssignedOnlyWhenNodeSupportsIt() = run {
        val e = Env(); e.addServer(serverCreate(v6 = true)); val r = ok(e.service.allocate(AllocateRequest(newKey())))
        assertNotNull(r.tunnel.addressV6); assertTrue(r.tunnel.addressV6!!.endsWith("/128"))
        assertEquals(2, e.agent.added[0].second.allowedIps.size)
    }

    @Test fun differentKeysGetDifferentAddresses() = run {
        val e = Env(); e.addServer()
        val a = ok(e.service.allocate(AllocateRequest(newKey()))); val b = ok(e.service.allocate(AllocateRequest(newKey())))
        assertEquals("10.66.1.2/32", a.tunnel.addressV4); assertEquals("10.66.1.3/32", b.tunnel.addressV4)
        assertNotEquals(a.sessionId, b.sessionId)
    }

    @Test fun sameKeyReusesSessionAndAddressWithFreshToken() = run {
        val e = Env(); e.addServer(); val key = newKey()
        val a = ok(e.service.allocate(AllocateRequest(key))); e.tick(100)
        val b = ok(e.service.allocate(AllocateRequest(key)))
        assertEquals(a.sessionId, b.sessionId); assertEquals(a.tunnel.addressV4, b.tunnel.addressV4); assertNotEquals(a.sessionToken, b.sessionToken)
        assertEquals(401, err(e.service.renew(a.sessionId, a.sessionToken)).status) // old token no longer valid
        ok(e.service.renew(b.sessionId, b.sessionToken))
        assertEquals(1, e.repo.tx { it.createStatement().executeQuery("SELECT COUNT(*) FROM vpn_session").use { r -> r.next(); r.getInt(1) } })
    }

    @Test fun capacityIsEnforcedAndFreedOnRelease() = run {
        val e = Env(); e.addServer(serverCreate(capacity = 2))
        val a = ok(e.service.allocate(AllocateRequest(newKey()))); ok(e.service.allocate(AllocateRequest(newKey())))
        assertEquals("NO_CAPACITY", err(e.service.allocate(AllocateRequest(newKey()))).code)
        ok(e.service.release(a.sessionId, a.sessionToken))
        val c = ok(e.service.allocate(AllocateRequest(newKey())))
        assertEquals("10.66.1.2/32", c.tunnel.addressV4) // freed address is reused
    }

    @Test fun noServersAtAll() = run { assertEquals("NO_CAPACITY", err(Env().service.allocate(AllocateRequest(newKey()))).code) }

    @Test fun unhealthyOrMaintenanceServersAreNeverUsed() = run {
        val e = Env(); e.addServer(serverCreate("down"), healthy = false); e.addServer(serverCreate("maint", status = "MAINTENANCE", subnet = "10.66.2.0/24"))
        assertEquals(503, err(e.service.allocate(AllocateRequest(newKey()))).status)
        assertEquals(0, e.agent.added.size)
    }

    @Test fun explicitUnavailableServerIsRefusedNotSwapped() = run {
        val e = Env(); e.addServer(serverCreate("srv-a")); e.addServer(serverCreate("srv-b", subnet = "10.66.2.0/24"))
        e.service.patchServer("srv-b", ServerPatch(status = "MAINTENANCE"))
        val x = err(e.service.allocate(AllocateRequest(newKey(), "srv-b"))); assertEquals(409, x.status); assertEquals("SERVER_UNAVAILABLE", x.code)
        assertEquals("srv-a", ok(e.service.allocate(AllocateRequest(newKey(), "srv-a"))).server.id)
    }

    @Test fun invalidInputRejected() = run {
        val e = Env(); e.addServer()
        for (bad in listOf("", "abc", "A".repeat(44), newKey() + "x")) assertEquals(400, err(e.service.allocate(AllocateRequest(bad))).status)
        assertEquals(400, err(e.service.allocate(AllocateRequest(newKey(), "Bad ID!"))).status)
        assertEquals(0, e.agent.added.size)
    }

    @Test fun perKeyRateLimit() = run {
        val e = Env(perKey = 3); e.addServer(); val key = newKey()
        repeat(3) { ok(e.service.allocate(AllocateRequest(key))) }
        val x = err(e.service.allocate(AllocateRequest(key))); assertEquals(429, x.status); assertNotNull(x.retryAfterSeconds)
    }

    @Test fun provisioningFailureRollsBackAndFreesAddress() = run {
        val e = Env(); e.addServer(); e.agent.failAdd = true
        assertEquals("PROVISIONING_FAILED", err(e.service.allocate(AllocateRequest(newKey()))).code)
        e.agent.failAdd = false
        assertEquals("10.66.1.2/32", ok(e.service.allocate(AllocateRequest(newKey()))).tunnel.addressV4)
    }

    @Test fun concurrentAllocationsNeverExceedCapacityOrDuplicateAddresses() = run {
        val e = Env(perIp = 1000); e.addServer(serverCreate(capacity = 10))
        val results = (1..40).map { async(Dispatchers.Default) { e.service.allocate(AllocateRequest(newKey())) } }.awaitAll()
        val oks = results.filterIsInstance<Outcome.Ok<AllocateResponse>>()
        assertEquals(10, oks.size)
        assertEquals(10, oks.map { it.value.tunnel.addressV4 }.toSet().size)
        assertTrue(results.filterIsInstance<Outcome.Err>().all { it.code == "NO_CAPACITY" })
    }

    @Test fun renewExtendsAndCapsAtMaxLifetime() = run {
        val e = Env(ttl = 900); e.addServer(); val a = ok(e.service.allocate(AllocateRequest(newKey())))
        e.clock.advance(400); val r = ok(e.service.renew(a.sessionId, a.sessionToken)); assertEquals(e.clock() + 900, r.expiresAt)
        val created = a.expiresAt - 900; val cap = created + 24 * 3600
        // keep renewing every 800 s (inside the TTL) until we are close to the 24 h cap
        while (e.clock() + 800 < cap) { e.clock.advance(800); ok(e.service.renew(a.sessionId, a.sessionToken)) }
        e.clock.advance(800)
        val last = e.service.renew(a.sessionId, a.sessionToken)
        // the final renewals are clamped to the cap, never beyond it
        if (last is Outcome.Ok) assertTrue(last.value.expiresAt <= cap)
        e.clock.advance(1000)
        assertEquals(410, err(e.service.renew(a.sessionId, a.sessionToken)).status)
    }

    @Test fun renewAfterExpiryIsGone() = run {
        val e = Env(ttl = 900); e.addServer(); val a = ok(e.service.allocate(AllocateRequest(newKey())))
        e.clock.advance(901); assertEquals("SESSION_GONE", err(e.service.renew(a.sessionId, a.sessionToken)).code)
        assertEquals("EXPIRED", ok(e.service.status(a.sessionId, a.sessionToken)).state)
    }

    @Test fun badTokensAndIdsAreUnauthorised() = run {
        val e = Env(); e.addServer(); val a = ok(e.service.allocate(AllocateRequest(newKey())))
        for (t in listOf(null, "", "wrong", a.sessionToken + "x", "x".repeat(500))) { assertEquals(401, err(e.service.renew(a.sessionId, t)).status); assertEquals(401, err(e.service.status(a.sessionId, t)).status); assertEquals(401, err(e.service.release(a.sessionId, t)).status) }
        assertEquals(401, err(e.service.renew("not-a-uuid", a.sessionToken)).status)
        assertEquals(401, err(e.service.renew("00000000-0000-0000-0000-000000000000", a.sessionToken)).status)
        assertTrue(e.agent.removed.isEmpty())
    }

    @Test fun releaseRemovesPeerAndIsIdempotent() = run {
        val e = Env(); e.addServer(); val key = newKey(); val a = ok(e.service.allocate(AllocateRequest(key)))
        ok(e.service.release(a.sessionId, a.sessionToken)); ok(e.service.release(a.sessionId, a.sessionToken))
        assertEquals(listOf("de-fra-1" to key), e.agent.removed)
        assertEquals("REVOKED", ok(e.service.status(a.sessionId, a.sessionToken)).state)
        assertEquals(410, err(e.service.renew(a.sessionId, a.sessionToken)).status)
    }

    @Test fun expiryWorkerRemovesPeersAndReservesAddressUntilNodeConfirms() = run {
        val e = Env(ttl = 900); e.addServer(serverCreate(capacity = 1)); val key = newKey(); ok(e.service.allocate(AllocateRequest(key)))
        e.tick(901)
        e.agent.failRemove = true
        assertEquals(0, e.service.expireDue())
        assertEquals("NO_CAPACITY", err(e.service.allocate(AllocateRequest(newKey()))).code) // address still reserved: node not confirmed
        e.agent.failRemove = false
        assertEquals(1, e.service.expireDue()); assertEquals(listOf("de-fra-1" to key), e.agent.removed)
        ok(e.service.allocate(AllocateRequest(newKey())))
    }

    @Test fun abandonedSessionsExpireWithoutRenewal() = run {
        val e = Env(ttl = 900); e.addServer(); ok(e.service.allocate(AllocateRequest(newKey()))); ok(e.service.allocate(AllocateRequest(newKey())))
        e.clock.advance(899); assertEquals(0, e.service.expireDue()); e.clock.advance(2); assertEquals(2, e.service.expireDue())
    }

    @Test fun healthChecksDriveAvailability() = run {
        val e = Env(); e.addServer(healthy = false)
        assertEquals(503, err(e.service.allocate(AllocateRequest(newKey()))).status)
        e.service.checkHealth(); ok(e.service.allocate(AllocateRequest(newKey())))
        e.agent.statusFor = { null }; e.service.checkHealth()
        assertEquals(503, err(e.service.allocate(AllocateRequest(newKey()))).status)
        assertFalse(e.service.listServers().servers.single().available)
        e.agent.statusFor = { AgentStatus(false, 0, emptyList(), "x") }; e.service.checkHealth() // interface down
        assertFalse(e.service.listServers().servers.single().available)
    }

    @Test fun sessionsArePushedBackWhenARestartedNodeRecovers() = run {
        val e = Env(); e.addServer(); val a = ok(e.service.allocate(AllocateRequest(newKey()))); val b = ok(e.service.allocate(AllocateRequest(newKey())))
        e.agent.added.clear()
        e.agent.statusFor = { null }; e.service.checkHealth()            // node unreachable (rebooting)
        assertTrue(e.agent.added.isEmpty())
        e.agent.statusFor = { AgentStatus(true, 0, emptyList(), "x") }; e.service.checkHealth()   // back, with no peers
        assertEquals(2, e.agent.added.size)
        assertEquals(setOf("10.66.1.2/32", "10.66.1.3/32"), e.agent.added.map { it.second.allowedIps.single() }.toSet())
        e.agent.added.clear(); e.service.checkHealth()                   // steady state: nothing re-pushed
        assertTrue(e.agent.added.isEmpty())
        e.tick(1000)                                                      // expired sessions are never resurrected
        e.agent.statusFor = { null }; e.service.checkHealth(); e.agent.statusFor = { AgentStatus(true, 0, emptyList(), "x") }; e.service.checkHealth()
        assertTrue(e.agent.added.isEmpty())
    }

    @Test fun staleHealthMakesServerUnavailable() = run {
        val e = Env(); e.addServer(); ok(e.service.allocate(AllocateRequest(newKey())))
        e.clock.advance(e.cfg.healthStaleSeconds + 1)
        assertFalse(e.service.listServers().servers.single().available)
    }

    @Test fun listingHidesDisabledAndReportsLoad() = run {
        val e = Env(); e.addServer(serverCreate(capacity = 4)); e.addServer(serverCreate("off", status = "DISABLED", subnet = "10.66.9.0/24"))
        ok(e.service.allocate(AllocateRequest(newKey()))); ok(e.service.allocate(AllocateRequest(newKey())))
        val l = e.service.listServers().servers
        assertEquals(listOf("de-fra-1"), l.map { it.id }); assertEquals(50, l[0].loadPercent); assertTrue(l[0].available)
        assertNull(e.service.getServer("off")); assertNotNull(e.service.getServer("de-fra-1"))
    }

    @Test fun adminCreateValidatesEverything() = run {
        val e = Env()
        val good = serverCreate()
        val bads = listOf(
            good.copy(id = "Bad_ID"), good.copy(countryCode = "de"), good.copy(publicKey = "nope"), good.copy(subnetV4 = "10.0.0.5/24"),
            good.copy(subnetV4 = "10.0.0.0/31"), good.copy(subnetV6 = "fd00::/48"), good.copy(dnsServers = emptyList()), good.copy(dnsServers = listOf("not-an-ip")),
            good.copy(mtu = 100), good.copy(capacity = -1), good.copy(status = "WEIRD"), good.copy(agentUrl = "ftp://x"), good.copy(probeUrl = "http://insecure"), good.copy(endpointPort = 0), good.copy(endpointHost = "bad host"),
        )
        for (b in bads) assertEquals(400, err(e.service.createServer(b)).status, b.toString())
        ok(e.service.createServer(good)); assertEquals(409, err(e.service.createServer(good)).status)
    }

    @Test fun adminPatchAndRevoke() = run {
        val e = Env(); e.addServer(); val a = ok(e.service.allocate(AllocateRequest(newKey())))
        ok(e.service.patchServer("de-fra-1", ServerPatch(status = "MAINTENANCE")))
        assertEquals(503, err(e.service.allocate(AllocateRequest(newKey()))).status)
        assertEquals(404, err(e.service.patchServer("nope", ServerPatch(capacity = 3))).status)
        assertEquals(400, err(e.service.patchServer("de-fra-1", ServerPatch(status = "X"))).status)
        assertEquals(400, err(e.service.patchServer("de-fra-1", ServerPatch(capacity = -5))).status)
        ok(e.service.adminRevoke(a.sessionId)); assertEquals("REVOKED", ok(e.service.status(a.sessionId, a.sessionToken)).state)
        assertEquals(404, err(e.service.adminRevoke("00000000-0000-0000-0000-000000000000")).status)
    }

    @Test fun purgeDeletesOldRevokedRowsOnly() = run {
        val e = Env(); e.addServer(); val a = ok(e.service.allocate(AllocateRequest(newKey()))); val b = ok(e.service.allocate(AllocateRequest(newKey())))
        ok(e.service.release(a.sessionId, a.sessionToken))
        assertEquals(0, e.service.purge()); e.clock.advance(e.cfg.revokedRetentionSeconds + 10)
        assertEquals(1, e.service.purge())
        assertEquals(401, err(e.service.status(a.sessionId, a.sessionToken)).status) // gone entirely
        ok(e.service.status(b.sessionId, b.sessionToken))
    }

    @Test fun sessionTableHoldsOnlyTheMinimumNeededToOperateTheTunnel() {
        // Exact allow-list: any new column about the user (client IP, device, UA, account...) must be a deliberate, reviewed change.
        val cols = TestDb.ds.connection.use { c -> c.createStatement().executeQuery("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'vpn_session'").use { r -> buildSet { while (r.next()) add(r.getString(1)) } } }
        assertEquals(setOf("id", "server_id", "client_public_key", "token_hash", "ipv4", "ipv6", "created_at", "expires_at", "revoked_at", "revoke_reason"), cols)
        val tables = TestDb.ds.connection.use { c -> c.createStatement().executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'").use { r -> buildSet { while (r.next()) add(r.getString(1)) } } }
        assertEquals(setOf("server_node", "vpn_session", "flyway_schema_history"), tables)
    }
}

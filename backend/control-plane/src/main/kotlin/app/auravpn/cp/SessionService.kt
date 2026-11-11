package app.auravpn.cp

import app.auravpn.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

sealed interface Outcome<out T> {
    data class Ok<T>(val value: T) : Outcome<T>
    data class Err(val status: Int, val code: String, val message: String, val retryAfterSeconds: Long? = null) : Outcome<Nothing>
}

@Serializable data class ServerCreate(
    val id: String, val name: String, val countryCode: String, val country: String, val city: String,
    val endpointHost: String, val endpointPort: Int = 51820, val publicKey: String, val subnetV4: String, val subnetV6: String? = null,
    val dnsServers: List<String>, val mtu: Int = 1280, val capacity: Int, val status: String = "MAINTENANCE", val agentUrl: String,
    val supportsIpv6: Boolean = false, val probeUrl: String? = null, val verifyUrl: String? = null,
)

@Serializable data class ServerPatch(val status: String? = null, val capacity: Int? = null, val name: String? = null)
@Serializable data class AdminServerView(val server: ServerCreate, val healthy: Boolean, val lastHealthAt: Long?, val activeSessions: Int, val reportedPeers: Int?)

/**
 * All business rules of the control plane. It never sees user traffic or DNS, and never stores client IP addresses:
 * a session is just (public key, assigned tunnel address, expiry). Blocking JDBC runs on the IO dispatcher.
 */
class SessionService(
    private val repo: Repo,
    private val agent: NodeAgentClient,
    private val cfg: Config,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    private val random: SecureRandom = SecureRandom(),
) {
    private val log = LoggerFactory.getLogger(SessionService::class.java)
    private val keyLimiter = RateLimiter(cfg.allocationsPerKeyPer10Min, 600, clock)
    private val idRegex = Regex("^[a-z0-9][a-z0-9-]{1,39}$")

    private fun err(status: Int, code: String, msg: String, retry: Long? = null) = Outcome.Err(status, code, msg, retry)
    private fun hash(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
    private fun newToken(): String = ByteArray(32).also { random.nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private fun info(c: Candidate, now: Long) = ServerInfo(
        c.server.id, c.server.name, c.server.countryCode, c.server.country, c.server.city, c.server.status.name,
        ServerSelector.loadPercent(c), ServerSelector.isAvailable(c, now, cfg.healthStaleSeconds), c.server.supportsIpv6, c.server.endpointHost, c.server.probeUrl,
    )

    suspend fun listServers(): ServerList = withContext(Dispatchers.IO) {
        val now = clock()
        val cands = repo.tx { repo.candidates(it) }.filter { it.server.status != ServerStatus.DISABLED }
        ServerList(cands.map { info(it, now) }, now)
    }

    suspend fun getServer(id: String): ServerInfo? = withContext(Dispatchers.IO) {
        val now = clock()
        repo.tx { repo.candidates(it) }.firstOrNull { it.server.id == id && it.server.status != ServerStatus.DISABLED }?.let { info(it, now) }
    }

    private sealed interface Alloc {
        data class Done(val session: SessionRow, val server: ServerRow, val token: String, val reused: Boolean, val activeAfter: Int) : Alloc
        data object NoneAvailable : Alloc
        data object Unavailable : Alloc
    }

    suspend fun allocate(req: AllocateRequest): Outcome<AllocateResponse> {
        if (!WireGuardKey.isValid(req.publicKey)) return err(400, "INVALID_REQUEST", "publicKey must be a valid WireGuard public key")
        val preferred = req.serverId
        if (preferred != null && !idRegex.matches(preferred)) return err(400, "INVALID_REQUEST", "serverId is malformed")
        val wait = keyLimiter.tryAcquire(req.publicKey)
        if (wait > 0) return err(429, "RATE_LIMITED", "Too many connection attempts. Please wait.", wait)

        val now = clock()
        val alloc = withContext(Dispatchers.IO) {
            repo.tx { c ->
                val cands = repo.candidates(c)
                val pick = ServerSelector.pick(cands, req.serverId, now, cfg.healthStaleSeconds)
                    ?: return@tx if (req.serverId != null) Alloc.Unavailable else Alloc.NoneAvailable
                val server = repo.getServer(c, pick.server.id, lock = true) ?: return@tx Alloc.Unavailable   // serialises allocations per node
                val token = newToken()
                val expires = now + cfg.sessionTtlSeconds
                val existing = repo.findActiveByKey(c, server.id, req.publicKey)
                if (existing != null) {
                    repo.reuseSession(c, existing.id, hash(token), expires)
                    return@tx Alloc.Done(existing.copy(tokenHash = hash(token), expiresAt = expires), server, token, true, pick.activeSessions)
                }
                val subnet = Ipv4Subnet.parse(server.subnetV4) ?: return@tx Alloc.Unavailable
                val used = repo.activeIpv4Indexes(c, server.id, subnet)
                if (used.size >= ServerSelector.effectiveCapacity(server)) return@tx if (req.serverId != null) Alloc.Unavailable else Alloc.NoneAvailable
                val idx = subnet.firstFree(used) ?: return@tx Alloc.NoneAvailable
                val v6 = if (server.supportsIpv6) server.subnetV6?.let { Ipv6Subnet.parse(it)?.clientAddress(idx) } else null
                val row = SessionRow(UUID.randomUUID(), server.id, req.publicKey, hash(token), subnet.clientAddress(idx), v6, now, expires, null, null)
                repo.insertSession(c, row)
                Alloc.Done(row, server, token, false, used.size + 1)
            }
        }
        when (alloc) {
            Alloc.NoneAvailable -> return err(503, "NO_CAPACITY", "No server has free capacity right now. Please try again later.")
            Alloc.Unavailable -> return err(409, "SERVER_UNAVAILABLE", "That server is not available. Please choose another.")
            is Alloc.Done -> {
                val s = alloc.session
                val allowed = listOf("${s.ipv4}/32") + listOfNotNull(s.ipv6?.let { "$it/128" })
                try {
                    agent.addPeer(alloc.server, AddPeerRequest(s.clientPublicKey, allowed))
                } catch (e: Exception) {
                    log.warn("provisioning failed on server {}: {}", alloc.server.id, e.javaClass.simpleName)
                    if (!alloc.reused) withContext(Dispatchers.IO) { repo.tx { repo.markRevoked(it, s.id, clock(), "PROVISION_FAILED") } }
                    return err(503, "PROVISIONING_FAILED", "The server could not accept your connection. Please try another location.")
                }
                val server = alloc.server
                val tunnel = TunnelConfig(
                    serverPublicKey = server.publicKey, endpointHost = server.endpointHost, endpointPort = server.endpointPort,
                    addressV4 = "${s.ipv4}/32", addressV6 = s.ipv6?.let { "$it/128" }, dns = server.dnsServers, mtu = server.mtu,
                    // IPv6 is always routed into the tunnel: if the node has no IPv6 the packets are dropped, never leaked.
                    allowedIps = listOf("0.0.0.0/0", "::/0"), persistentKeepalive = 25, verifyUrl = server.verifyUrl,
                )
                val cand = Candidate(server, alloc.activeAfter)
                return Outcome.Ok(AllocateResponse(s.id.toString(), alloc.token, s.expiresAt, now + cfg.sessionTtlSeconds / 3, info(cand, now), tunnel))
            }
        }
    }

    private suspend fun authed(id: String, token: String?): SessionRow? {
        val uuid = runCatching { UUID.fromString(id) }.getOrNull() ?: return null
        if (token.isNullOrEmpty() || token.length > 128) return null
        val s = withContext(Dispatchers.IO) { repo.tx { repo.getSession(it, uuid) } } ?: return null
        return if (MessageDigest.isEqual(s.tokenHash, hash(token))) s else null
    }

    suspend fun renew(id: String, token: String?): Outcome<RenewResponse> {
        val s = authed(id, token) ?: return err(401, "UNAUTHORIZED", "Invalid session or token")
        val now = clock()
        if (s.revokedAt != null || now >= s.expiresAt) return err(410, "SESSION_GONE", "This session has ended. Please reconnect.")
        val cap = s.createdAt + cfg.maxSessionLifetimeSeconds
        if (now >= cap) return err(410, "SESSION_GONE", "The maximum session length was reached. Please reconnect.")
        val expires = minOf(now + cfg.sessionTtlSeconds, cap)
        withContext(Dispatchers.IO) { repo.tx { repo.setExpiry(it, s.id, expires) } }
        return Outcome.Ok(RenewResponse(s.id.toString(), expires, now + cfg.sessionTtlSeconds / 3))
    }

    suspend fun status(id: String, token: String?): Outcome<SessionStatus> {
        val s = authed(id, token) ?: return err(401, "UNAUTHORIZED", "Invalid session or token")
        val now = clock()
        val state = when { s.revokedAt != null -> "REVOKED"; now >= s.expiresAt -> "EXPIRED"; else -> "ACTIVE" }
        return Outcome.Ok(SessionStatus(s.id.toString(), state, s.expiresAt))
    }

    suspend fun release(id: String, token: String?): Outcome<Unit> {
        val s = authed(id, token) ?: return err(401, "UNAUTHORIZED", "Invalid session or token")
        if (s.revokedAt == null) revoke(s, "RELEASED_BY_CLIENT")
        return Outcome.Ok(Unit)
    }

    /** Removes the peer from its node, then frees the address. If the node is unreachable the session is queued for retry. */
    suspend fun revoke(s: SessionRow, reason: String): Boolean {
        val server = withContext(Dispatchers.IO) { repo.tx { repo.getServer(it, s.serverId) } }
        val removed = server != null && try { agent.removePeer(server, s.clientPublicKey); true } catch (e: Exception) { log.warn("peer removal failed on {}: {}", s.serverId, e.javaClass.simpleName); false }
        withContext(Dispatchers.IO) {
            repo.tx { c -> if (removed) repo.markRevoked(c, s.id, clock(), reason) else repo.setExpiry(c, s.id, clock()) }
        }
        return removed
    }

    /** Revokes every session past its expiry. The address stays reserved until the node confirms the peer is gone. */
    suspend fun expireDue(): Int {
        val due = withContext(Dispatchers.IO) { repo.tx { repo.dueSessions(it, clock()) } }
        var n = 0
        for (s in due) if (revoke(s, "EXPIRED")) n++
        return n
    }

    suspend fun checkHealth() {
        val servers = withContext(Dispatchers.IO) { repo.tx { repo.listServers(it) } }.filter { it.status != ServerStatus.DISABLED }
        for (s in servers) {
            val st = try { agent.status(s) } catch (e: Exception) { null }
            val up = st?.interfaceUp == true
            withContext(Dispatchers.IO) { repo.tx { repo.recordHealth(it, s.id, up, clock(), st?.peerCount) } }
            // A node that was unreachable may have lost its peers (reboot/restart): push every live session back.
            if (up && !s.healthy) reconcileNode(s)
        }
    }

    /** Re-adds every unexpired, unrevoked session of [s] to its node. addPeer is idempotent. Returns how many were pushed. */
    suspend fun reconcileNode(s: ServerRow): Int {
        val now = clock()
        val live = withContext(Dispatchers.IO) { repo.tx { repo.allActive(it, s.id) } }.filter { it.expiresAt > now }
        var n = 0
        for (x in live) {
            try { agent.addPeer(s, AddPeerRequest(x.clientPublicKey, listOf("${x.ipv4}/32") + listOfNotNull(x.ipv6?.let { "$it/128" }))); n++ }
            catch (e: Exception) { log.warn("reconcile failed on {}: {}", s.id, e.javaClass.simpleName) }
        }
        if (n > 0) log.info("reconciled {} session(s) onto {}", n, s.id)
        return n
    }

    fun purge(): Int = repo.tx { repo.purgeRevoked(it, clock() - cfg.revokedRetentionSeconds) }

    // ---------------------------------------------------------------- admin
    private fun validateCreate(r: ServerCreate): String? = when {
        !idRegex.matches(r.id) -> "id must be lowercase letters, digits and dashes (2-40 chars)"
        r.name.isBlank() || r.name.length > 80 || r.city.isBlank() || r.country.isBlank() -> "name, city and country are required"
        !Regex("^[A-Z]{2}$").matches(r.countryCode) -> "countryCode must be ISO 3166-1 alpha-2 in capitals"
        !Regex("^[A-Za-z0-9.-]{1,253}$").matches(r.endpointHost) -> "endpointHost is invalid"
        r.endpointPort !in 1..65535 -> "endpointPort is invalid"
        !WireGuardKey.isValid(r.publicKey) -> "publicKey must be the node's WireGuard public key"
        Ipv4Subnet.parse(r.subnetV4) == null -> "subnetV4 must be a network address like 10.66.1.0/24"
        r.subnetV6 != null && Ipv6Subnet.parse(r.subnetV6) == null -> "subnetV6 must be a /64 network address"
        r.dnsServers.isEmpty() || r.dnsServers.any { Ipv4Subnet.parseV4(it) == null && !(it.contains(':') && runCatching { java.net.InetAddress.getByName(it) }.isSuccess) } -> "dnsServers must be IP addresses"
        r.mtu !in 1280..1500 -> "mtu must be between 1280 and 1500"
        r.capacity < 0 -> "capacity must not be negative"
        runCatching { ServerStatus.valueOf(r.status) }.isFailure -> "status must be ACTIVE, MAINTENANCE or DISABLED"
        !(r.agentUrl.startsWith("https://") || r.agentUrl.startsWith("http://")) -> "agentUrl must be http(s)"
        r.probeUrl != null && !r.probeUrl.startsWith("https://") -> "probeUrl must be https"
        r.verifyUrl != null && !(r.verifyUrl.startsWith("https://") || r.verifyUrl.startsWith("http://")) -> "verifyUrl must be http(s)"
        else -> null
    }

    suspend fun createServer(r: ServerCreate): Outcome<ServerCreate> {
        validateCreate(r)?.let { return err(400, "INVALID_REQUEST", it) }
        return withContext(Dispatchers.IO) {
            try {
                repo.tx { c ->
                    if (repo.getServer(c, r.id) != null) return@tx err(409, "CONFLICT", "A server with that id already exists")
                    repo.insertServer(c, ServerRow(r.id, r.name, r.countryCode, r.country, r.city, r.endpointHost, r.endpointPort, r.publicKey, r.subnetV4, r.subnetV6, r.dnsServers, r.mtu, r.capacity, ServerStatus.valueOf(r.status), r.agentUrl, r.supportsIpv6, r.probeUrl, r.verifyUrl, false, null, null, clock()))
                    Outcome.Ok(r)
                }
            } catch (e: java.sql.SQLException) { err(400, "INVALID_REQUEST", "The server could not be stored") }
        }
    }

    suspend fun patchServer(id: String, p: ServerPatch): Outcome<Unit> {
        val st = p.status?.let { s -> runCatching { ServerStatus.valueOf(s) }.getOrNull() ?: return err(400, "INVALID_REQUEST", "unknown status") }
        if (p.capacity != null && p.capacity < 0) return err(400, "INVALID_REQUEST", "capacity must not be negative")
        if (p.name != null && (p.name.isBlank() || p.name.length > 80)) return err(400, "INVALID_REQUEST", "invalid name")
        val ok = withContext(Dispatchers.IO) { repo.tx { repo.updateServer(it, id, st, p.capacity, p.name) } }
        return if (ok) Outcome.Ok(Unit) else err(404, "NOT_FOUND", "No such server")
    }

    suspend fun adminServers(): List<AdminServerView> = withContext(Dispatchers.IO) {
        repo.tx { repo.candidates(it) }.map { (s, n) ->
            AdminServerView(ServerCreate(s.id, s.name, s.countryCode, s.country, s.city, s.endpointHost, s.endpointPort, s.publicKey, s.subnetV4, s.subnetV6, s.dnsServers, s.mtu, s.capacity, s.status.name, s.agentUrl, s.supportsIpv6, s.probeUrl, s.verifyUrl), s.healthy, s.lastHealthAt, n, s.reportedPeers)
        }
    }

    suspend fun adminRevoke(id: String): Outcome<Unit> {
        val uuid = runCatching { UUID.fromString(id) }.getOrNull() ?: return err(400, "INVALID_REQUEST", "bad session id")
        val s = withContext(Dispatchers.IO) { repo.tx { repo.getSession(it, uuid) } } ?: return err(404, "NOT_FOUND", "No such session")
        if (s.revokedAt == null) revoke(s, "REVOKED_BY_ADMIN")
        return Outcome.Ok(Unit)
    }
}

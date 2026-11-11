package app.auravpn.cp

import app.auravpn.shared.*
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.security.SecureRandom
import java.util.Base64

/** One real PostgreSQL per test JVM (no Docker needed); tables are truncated between tests. */
object TestDb {
    private val pg: EmbeddedPostgres by lazy { EmbeddedPostgres.builder().start() }
    val ds by lazy { Database.connect(pg.getJdbcUrl("postgres", "postgres"), "postgres", "postgres", 20) }
    fun reset() { ds.connection.use { c -> c.createStatement().execute("TRUNCATE vpn_session, server_node CASCADE") } }
}

class MutableClock(var now: Long = 1_800_000_000L) : () -> Long {
    override fun invoke() = now
    fun advance(s: Long) { now += s }
}

class FakeAgent : NodeAgentClient {
    val added = mutableListOf<Pair<String, AddPeerRequest>>()
    val removed = mutableListOf<Pair<String, String>>()
    var failAdd = false
    var failRemove = false
    var statusFor: (String) -> AgentStatus? = { AgentStatus(true, 0, emptyList(), "fake") }
    override suspend fun addPeer(server: ServerRow, req: AddPeerRequest) { if (failAdd) throw AgentException("down"); added += server.id to req }
    override suspend fun removePeer(server: ServerRow, publicKey: String) { if (failRemove) throw AgentException("down"); removed += server.id to publicKey }
    override suspend fun status(server: ServerRow): AgentStatus = statusFor(server.id) ?: throw AgentException("down")
}

fun newKey(): String = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it); it[0] = 1 })

val adminTokenForTests = "a".repeat(40)
fun testConfig(ttl: Long = 900, perKey: Int = 10, perIp: Int = 100) = Config(
    dbUrl = "unused", dbUser = "u", dbPassword = "p", adminToken = adminTokenForTests, agentSecret = ByteArray(32) { 7 },
    sessionTtlSeconds = ttl, allocationsPerKeyPer10Min = perKey, allocationsPerIpPerMinute = perIp,
)

fun serverCreate(id: String = "de-fra-1", capacity: Int = 5, status: String = "ACTIVE", v6: Boolean = false, subnet: String = "10.66.1.0/24") = ServerCreate(
    id = id, name = "Frankfurt 1", countryCode = "DE", country = "Germany", city = "Frankfurt",
    endpointHost = "fra1.example.net", endpointPort = 51820, publicKey = newKey(), subnetV4 = subnet,
    subnetV6 = if (v6) "fd00:abcd:0:1::/64" else null, dnsServers = listOf("10.66.1.1"), mtu = 1280, capacity = capacity,
    status = status, agentUrl = "https://fra1.example.net:8443", supportsIpv6 = v6, probeUrl = "https://fra1.example.net/probe",
)

class Env(ttl: Long = 900, perKey: Int = 10, perIp: Int = 100) {
    val clock = MutableClock()
    val agent = FakeAgent()
    val cfg = testConfig(ttl, perKey, perIp)
    val repo = Repo(TestDb.ds)
    val service = SessionService(repo, agent, cfg, clock)
    /** Advances time like the real health worker would: nodes keep reporting healthy. */
    suspend fun tick(seconds: Long) {
        clock.advance(seconds)
        repo.tx { c -> repo.listServers(c).filter { it.healthy }.forEach { repo.recordHealth(c, it.id, true, clock(), 0) } }
    }
    suspend fun addServer(s: ServerCreate = serverCreate(), healthy: Boolean = true): ServerCreate {
        check(service.createServer(s) is Outcome.Ok) { "server create failed" }
        if (healthy) repo.tx { repo.recordHealth(it, s.id, true, clock(), 0) }
        return s
    }
}

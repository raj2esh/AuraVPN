package app.auravpn.dev

import app.auravpn.cp.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * DEVELOPMENT / TEST ONLY. Runs the real control plane on an embedded PostgreSQL (no Docker, no root) and registers ONE
 * server: the LAN test peer (infrastructure/testpeer). Binds 0.0.0.0 so a phone on the same Wi-Fi can reach it.
 * Args: --lan-ip --peer-json --agent-secret-file --admin-token-file --pgdata [--port 8080] [--agent-url http://127.0.0.1:8443] [--ttl 900]
 */
fun main(args: Array<String>) {
    val a = args.toList().chunked(2).associate { it[0] to it[1] }
    fun req(k: String) = a[k] ?: error("missing $k")
    val pg = EmbeddedPostgres.builder().setDataDirectory(File(req("--pgdata"))).setCleanDataDirectory(true).start()
    val secret = File(req("--agent-secret-file")).readText().trim().toByteArray()
    val admin = File(req("--admin-token-file")).readText().trim()
    val port = a["--port"]?.toInt() ?: 8080
    val cfg = Config(port = port, dbUrl = pg.getJdbcUrl("postgres", "postgres"), dbUser = "postgres", dbPassword = "dev", adminToken = admin, agentSecret = secret, sessionTtlSeconds = a["--ttl"]?.toLong() ?: 900)
    val ds = Database.connect(cfg.dbUrl, cfg.dbUser, cfg.dbPassword)
    val service = SessionService(Repo(ds), KtorNodeAgentClient(secret), cfg)
    val pubKey = Json.parseToJsonElement(File(req("--peer-json")).readText()).jsonObject["publicKey"]!!.jsonPrimitive.content
    val server = ServerCreate(
        id = "lan-test-1", name = "LAN test peer", countryCode = "ZZ", country = "Test network", city = "Local lab (test peer)",
        endpointHost = req("--lan-ip"), endpointPort = 51820, publicKey = pubKey, subnetV4 = "10.66.1.0/24", subnetV6 = null,
        dnsServers = listOf("10.66.1.1"), mtu = 1280, capacity = 5, status = "ACTIVE", agentUrl = a["--agent-url"] ?: "http://127.0.0.1:8443",
        supportsIpv6 = false, probeUrl = null, verifyUrl = "http://10.66.1.1/whoami",
    )
    runBlocking { service.createServer(server).let { println("seed: $it".replace(pubKey, "<key>")) } }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    scope.launch { while (isActive) { runCatching { service.checkHealth() }; delay(cfg.healthIntervalSeconds * 1000) } }
    scope.launch { while (isActive) { runCatching { service.expireDue() }; delay(5_000) } }
    println("DEV STACK READY on 0.0.0.0:$port (control plane + embedded PostgreSQL). Test-only; not for production.")
    embeddedServer(Netty, port = port, host = "0.0.0.0") { auraModule(service, cfg) }.start(wait = true)
}

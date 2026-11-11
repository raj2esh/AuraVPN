package app.auravpn.cp

import app.auravpn.shared.WireGuardKey
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.File

private val log = LoggerFactory.getLogger("main")

/** Loads infrastructure/servers.json (see docs/DEPLOYMENT.md). Existing servers are never modified by this file. */
fun seedServers(service: SessionService, path: String) = runBlocking {
    val list = Json { ignoreUnknownKeys = true }.decodeFromString<List<ServerCreate>>(File(path).readText())
    for (s in list) when (val r = service.createServer(s)) {
        is Outcome.Ok -> log.info("seeded server {}", s.id)
        is Outcome.Err -> if (r.code != "CONFLICT") error("servers file entry '${s.id}' is invalid: ${r.message}") else log.info("server {} already exists, left unchanged", s.id)
    }
}

fun main() {
    val cfg = Config.fromEnv(System.getenv())
    val ds = Database.connect(cfg.dbUrl, cfg.dbUser, cfg.dbPassword)
    val service = SessionService(Repo(ds), KtorNodeAgentClient(cfg.agentSecret), cfg)
    System.getenv("SERVERS_FILE")?.takeIf { it.isNotBlank() }?.let { seedServers(service, it) }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    fun every(seconds: Long, name: String, block: suspend () -> Unit) = scope.launch {
        while (isActive) { try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.warn("{} failed: {}", name, e.javaClass.simpleName) }; delay(seconds * 1000) }
    }
    every(30, "expiry") { service.expireDue() }
    every(cfg.healthIntervalSeconds, "health") { service.checkHealth() }
    every(3600, "purge") { service.purge() }

    embeddedServer(Netty, port = cfg.port) { auraModule(service, cfg) }.start(wait = true)
}

package app.auravpn.agent

import app.auravpn.shared.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

const val AGENT_VERSION = "0.1.0"
private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private val peerMapSerializer = MapSerializer(String.serializer(), ListSerializer(String.serializer()))

data class CommandResult(val exit: Int, val stdout: String, val stderr: String)
fun interface CommandRunner { fun run(args: List<String>): CommandResult }

/** Runs a program directly (never through a shell), so peer data can never be interpreted as shell syntax. */
object ProcessRunner : CommandRunner {
    override fun run(args: List<String>): CommandResult {
        val p = ProcessBuilder(args).redirectErrorStream(false).start()
        val out = p.inputStream.bufferedReader().readText(); val err = p.errorStream.bufferedReader().readText()
        return CommandResult(if (p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) p.exitValue() else -1, out, err)
    }
}

class AgentException(message: String) : Exception(message)

/** Thin wrapper over the `wg` tool for one interface. Inputs are validated before any command is built. */
class WireGuardController(private val iface: String, private val runner: CommandRunner, private val wg: String = "wg") {
    init { require(Regex("^[a-zA-Z0-9_-]{1,15}$").matches(iface)) { "invalid interface name" } }
    private val v4 = Regex("^(\\d{1,3}\\.){3}\\d{1,3}/32$")
    private val v6 = Regex("^[0-9a-fA-F:]+/128$")

    fun validAllowedIps(ips: List<String>) = ips.size in 1..2 && ips.all { (v4.matches(it) && Ipv4Subnet.parseV4(it.substringBefore('/')) != null) || (v6.matches(it) && runCatching { java.net.InetAddress.getByName(it.substringBefore('/')) }.isSuccess) }

    fun addPeer(key: String, allowedIps: List<String>) {
        require(WireGuardKey.isValid(key)) { "bad key" }; require(validAllowedIps(allowedIps)) { "bad allowed-ips" }
        check(runner.run(listOf(wg, "set", iface, "peer", key, "allowed-ips", allowedIps.joinToString(","))))
    }

    fun removePeer(key: String) {
        require(WireGuardKey.isValid(key)) { "bad key" }
        check(runner.run(listOf(wg, "set", iface, "peer", key, "remove")))
    }

    private fun check(r: CommandResult) { if (r.exit != 0) throw AgentException("wg exited with ${r.exit}") }

    /** Parses `wg show <iface> dump`: first line = interface, following lines = peers (tab separated). */
    fun status(): AgentStatus {
        val r = runner.run(listOf(wg, "show", iface, "dump"))
        if (r.exit != 0) return AgentStatus(false, 0, emptyList(), AGENT_VERSION)
        val lines = r.stdout.lines().filter { it.isNotBlank() }
        val peers = lines.drop(1).mapNotNull { l ->
            val f = l.split('\t'); if (f.size < 7) null else PeerStat(f[0], f[4].toLongOrNull() ?: 0, f[5].toLongOrNull() ?: 0, f[6].toLongOrNull() ?: 0)
        }
        return AgentStatus(lines.isNotEmpty(), peers.size, peers, AGENT_VERSION)
    }
}

/** Remembers peers across agent/host restarts (wg runtime state is lost on reboot). Written atomically. */
class PeerStore(private val file: File) {
    private val peers = LinkedHashMap<String, List<String>>()
    init { if (file.exists()) runCatching { peers.putAll(json.decodeFromString(peerMapSerializer, file.readText())) } }
    @Synchronized fun all(): Map<String, List<String>> = peers.toMap()
    @Synchronized fun put(key: String, ips: List<String>) { peers[key] = ips; save() }
    @Synchronized fun remove(key: String) { if (peers.remove(key) != null) save() }
    /** Which key already owns this address (used to refuse duplicate allowed-ips). */
    @Synchronized fun ownerOf(ip: String): String? = peers.entries.firstOrNull { ip in it.value }?.key
    private fun save() {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(peerMapSerializer, peers))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}

fun Application.agentModule(wg: WireGuardController, store: PeerStore, secret: ByteArray, clock: () -> Long = { System.currentTimeMillis() / 1000 }) {
    val log = LoggerFactory.getLogger("agent")
    require(secret.size >= 32) { "shared secret must be at least 32 bytes" }
    install(ContentNegotiation) { json(json) }
    install(StatusPages) {
        exception<IllegalArgumentException> { call, _ -> call.respond(HttpStatusCode.BadRequest, ErrorBody("INVALID_REQUEST", "invalid input")) }
        exception<AgentException> { call, e -> log.warn("wg failure: {}", e.message); call.respond(HttpStatusCode.BadGateway, ErrorBody("WG_FAILED", "WireGuard command failed")) }
        exception<Throwable> { call, e -> log.error("unhandled {}", e.javaClass.simpleName); call.respond(HttpStatusCode.InternalServerError, ErrorBody("INTERNAL", "internal error")) }
    }

    suspend fun ApplicationCall.authenticated(): ByteArray? {
        val body = receive<ByteArray>()
        val ok = AgentAuth.verify(secret, request.httpMethod.value, request.uri, request.headers[AgentAuth.HEADER_TS], request.headers[AgentAuth.HEADER_SIG], body, clock())
        if (!ok) { respond(HttpStatusCode.Unauthorized, ErrorBody("UNAUTHORIZED", "bad signature")); return null }
        return body
    }

    routing {
        get("/v1/status") { call.authenticated() ?: return@get; call.respond(wg.status()) }
        post("/v1/peers") {
            val body = call.authenticated() ?: return@post
            val req = try { json.decodeFromString<AddPeerRequest>(body.decodeToString()) } catch (e: Exception) { throw IllegalArgumentException("bad body") }
            require(WireGuardKey.isValid(req.publicKey)); require(wg.validAllowedIps(req.allowedIps))
            // Defence in depth: never let two keys claim the same tunnel address.
            req.allowedIps.firstOrNull { ip -> store.ownerOf(ip)?.let { it != req.publicKey } == true }?.let {
                return@post call.respond(HttpStatusCode.Conflict, ErrorBody("ADDRESS_IN_USE", "address already assigned to another peer"))
            }
            wg.addPeer(req.publicKey, req.allowedIps); store.put(req.publicKey, req.allowedIps)
            call.respond(HttpStatusCode.NoContent)
        }
        delete("/v1/peers") {
            call.authenticated() ?: return@delete
            val key = call.request.queryParameters["key"] ?: throw IllegalArgumentException("key required")
            require(WireGuardKey.isValid(key))
            wg.removePeer(key); store.remove(key)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

/** On start, re-apply every remembered peer so a node reboot does not silently drop live sessions. */
fun restorePeers(wg: WireGuardController, store: PeerStore) { store.all().forEach { (k, ips) -> runCatching { wg.addPeer(k, ips) } } }

fun runAgentMain() {
    val env = System.getenv()
    val secret = (env["AGENT_SHARED_SECRET"] ?: error("AGENT_SHARED_SECRET is required")).toByteArray()
    val wg = WireGuardController(env["WG_INTERFACE"] ?: "wg0", ProcessRunner)
    val store = PeerStore(File(env["PEER_STORE"] ?: "/var/lib/aura-agent/peers.json"))
    restorePeers(wg, store)
    embeddedServer(Netty, port = env["PORT"]?.toInt() ?: 8443, host = env["BIND"] ?: "127.0.0.1") { agentModule(wg, store, secret) }.start(wait = true)
}

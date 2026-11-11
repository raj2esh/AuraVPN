package app.auravpn.cp

import app.auravpn.shared.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.security.MessageDigest

const val API_VERSION = "0.1.0"
private val logger = LoggerFactory.getLogger("api")
private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private suspend fun ApplicationCall.fail(e: Outcome.Err) {
    e.retryAfterSeconds?.let { response.headers.append(HttpHeaders.RetryAfter, it.toString()) }
    respond(HttpStatusCode.fromValue(e.status), ErrorBody(e.code, e.message))
}

private suspend inline fun <reified T : Any> ApplicationCall.reply(o: Outcome<T>, ok: HttpStatusCode = HttpStatusCode.OK) {
    when (o) { is Outcome.Ok -> if (o.value is Unit) respond(HttpStatusCode.NoContent) else respond(ok, o.value); is Outcome.Err -> fail(o) }
}

/** Bounded body read: request bodies here are tiny, so anything larger is rejected before parsing. */
private suspend inline fun <reified T> ApplicationCall.receiveBounded(max: Int = 8 * 1024): T? {
    val len = request.contentLength()
    if (len != null && len > max) return null
    val text = receiveText()
    if (text.length > max) return null
    return try { json.decodeFromString<T>(text) } catch (e: SerializationException) { null } catch (e: IllegalArgumentException) { null }
}

private fun ApplicationCall.bearer(): String? =
    request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()

private fun ApplicationCall.clientKey(trustProxy: Boolean): String =
    if (trustProxy) request.headers["X-Forwarded-For"]?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() } ?: request.origin.remoteHost
    else request.origin.remoteHost

fun Application.auraModule(service: SessionService, cfg: Config, clock: () -> Long = { System.currentTimeMillis() / 1000 }) {
    install(ContentNegotiation) { json(json) }
    install(StatusPages) {
        exception<Throwable> { call, e ->
            logger.error("unhandled {}", e.javaClass.simpleName) // class only: messages may contain request data
            call.respond(HttpStatusCode.InternalServerError, ErrorBody("INTERNAL", "Something went wrong. Please try again."))
        }
        status(HttpStatusCode.NotFound) { call, _ -> call.respond(HttpStatusCode.NotFound, ErrorBody("NOT_FOUND", "Not found")) }
        status(HttpStatusCode.MethodNotAllowed) { call, _ -> call.respond(HttpStatusCode.MethodNotAllowed, ErrorBody("METHOD_NOT_ALLOWED", "Method not allowed")) }
    }

    val ipAllocLimiter = RateLimiter(cfg.allocationsPerIpPerMinute, 60, clock)
    val ipReadLimiter = RateLimiter(120, 60, clock)
    val adminLimiter = RateLimiter(20, 60, clock)
    val adminHash = MessageDigest.getInstance("SHA-256").digest(cfg.adminToken.toByteArray())

    fun ApplicationCall.adminOk(): Boolean {
        val t = bearer() ?: return false
        return MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(t.toByteArray()), adminHash)
    }

    routing {
        get("/api/v1/health") {
            val servers = service.listServers().servers
            call.respond(HealthResponse("ok", servers.count { it.available }, API_VERSION))
        }
        // Lets the app verify its public address through the tunnel without a third-party service. The address is
        // returned to the caller and never stored or logged.
        get("/api/v1/whoami") {
            val ip = call.clientKey(cfg.trustProxy)
            val w = ipReadLimiter.tryAcquire(ip)
            if (w > 0) return@get call.fail(Outcome.Err(429, "RATE_LIMITED", "Too many requests", w))
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            call.respond(IpResponse(ip))
        }
        get("/api/v1/servers") {
            val w = ipReadLimiter.tryAcquire(call.clientKey(cfg.trustProxy))
            if (w > 0) return@get call.fail(Outcome.Err(429, "RATE_LIMITED", "Too many requests", w))
            call.respond(service.listServers())
        }
        get("/api/v1/servers/{id}") {
            val s = service.getServer(call.parameters["id"].orEmpty())
            if (s == null) call.fail(Outcome.Err(404, "NOT_FOUND", "No such server")) else call.respond(s)
        }
        post("/api/v1/session/allocate") {
            val w = ipAllocLimiter.tryAcquire(call.clientKey(cfg.trustProxy))
            if (w > 0) return@post call.fail(Outcome.Err(429, "RATE_LIMITED", "Too many connection attempts. Please wait.", w))
            val req = call.receiveBounded<AllocateRequest>() ?: return@post call.fail(Outcome.Err(400, "INVALID_REQUEST", "Malformed request"))
            call.reply(service.allocate(req))
        }
        post("/api/v1/session/{id}/renew") { call.reply(service.renew(call.parameters["id"].orEmpty(), call.bearer())) }
        get("/api/v1/session/{id}/status") { call.reply(service.status(call.parameters["id"].orEmpty(), call.bearer())) }
        delete("/api/v1/session/{id}") { call.reply(service.release(call.parameters["id"].orEmpty(), call.bearer())) }

        route("/admin/api/v1") {
            intercept(ApplicationCallPipeline.Plugins) {
                val w = adminLimiter.tryAcquire(call.clientKey(cfg.trustProxy))
                if (w > 0) { call.fail(Outcome.Err(429, "RATE_LIMITED", "Too many requests", w)); finish(); return@intercept }
                if (!call.adminOk()) { call.fail(Outcome.Err(401, "UNAUTHORIZED", "Admin token required")); finish() }
            }
            get("/servers") { call.respond(service.adminServers()) }
            post("/servers") {
                val r = call.receiveBounded<ServerCreate>(32 * 1024) ?: return@post call.fail(Outcome.Err(400, "INVALID_REQUEST", "Malformed request"))
                call.reply(service.createServer(r), HttpStatusCode.Created)
            }
            patch("/servers/{id}") {
                val p = call.receiveBounded<ServerPatch>() ?: return@patch call.fail(Outcome.Err(400, "INVALID_REQUEST", "Malformed request"))
                call.reply(service.patchServer(call.parameters["id"].orEmpty(), p))
            }
            post("/sessions/{id}/revoke") { call.reply(service.adminRevoke(call.parameters["id"].orEmpty())) }
        }
        get("/admin") {
            val html = object {}.javaClass.getResource("/admin.html")?.readText() ?: "admin console missing"
            call.response.headers.append("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'")
            call.respondText(html, ContentType.Text.Html)
        }
    }
}

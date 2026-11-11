package app.auravpn.cp

import app.auravpn.shared.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Before
import kotlin.test.*

class ApiTest {
    @Before fun reset() = TestDb.reset()
    private val json = Json { ignoreUnknownKeys = true }
    private fun withApi(env: Env = Env(), block: suspend ApplicationTestBuilder.(Env) -> Unit) = testApplication {
        application { auraModule(env.service, env.cfg, env.clock) }
        runBlocking { env.addServer() }
        block(env)
    }
    private suspend fun ApplicationTestBuilder.allocate(key: String = newKey()) =
        client.post("/api/v1/session/allocate") { contentType(ContentType.Application.Json); setBody(json.encodeToString(AllocateRequest(key))) }

    @Test fun healthAndServerList() = withApi {
        val h = json.decodeFromString<HealthResponse>(client.get("/api/v1/health").bodyAsText()); assertEquals("ok", h.status); assertEquals(1, h.serversAvailable)
        val l = json.decodeFromString<ServerList>(client.get("/api/v1/servers").bodyAsText()); assertEquals("de-fra-1", l.servers.single().id)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/servers/de-fra-1").status); assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/servers/zz-none").status)
    }

    @Test fun allocateRenewStatusDeleteOverHttp() = withApi {
        val r = allocate(); assertEquals(HttpStatusCode.OK, r.status)
        val a = json.decodeFromString<AllocateResponse>(r.bodyAsText())
        val auth = { b: HttpRequestBuilder -> b.header(HttpHeaders.Authorization, "Bearer ${a.sessionToken}") }
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/session/${a.sessionId}/renew") { auth(this) }.status)
        assertEquals("ACTIVE", json.decodeFromString<SessionStatus>(client.get("/api/v1/session/${a.sessionId}/status") { auth(this) }.bodyAsText()).state)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/session/${a.sessionId}/renew").status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/session/${a.sessionId}") { auth(this) }.status)
        assertEquals(HttpStatusCode.Gone, client.post("/api/v1/session/${a.sessionId}/renew") { auth(this) }.status)
    }

    @Test fun errorsHaveStableJsonShape() = withApi {
        val bad = client.post("/api/v1/session/allocate") { contentType(ContentType.Application.Json); setBody("""{"publicKey":"x"}""") }
        assertEquals(HttpStatusCode.BadRequest, bad.status); assertEquals("INVALID_REQUEST", json.decodeFromString<ErrorBody>(bad.bodyAsText()).error)
        val garbage = client.post("/api/v1/session/allocate") { contentType(ContentType.Application.Json); setBody("{not json") }
        assertEquals(HttpStatusCode.BadRequest, garbage.status)
        val missing = client.get("/nope"); assertEquals(HttpStatusCode.NotFound, missing.status); assertEquals("NOT_FOUND", json.decodeFromString<ErrorBody>(missing.bodyAsText()).error)
    }

    @Test fun oversizedBodyRejected() = withApi {
        val r = client.post("/api/v1/session/allocate") { contentType(ContentType.Application.Json); setBody("""{"publicKey":"${"A".repeat(20_000)}"}""") }
        assertEquals(HttpStatusCode.BadRequest, r.status)
    }

    @Test fun whoamiReturnsCallerAddressUncached() = withApi {
        val r = client.get("/api/v1/whoami"); assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(json.decodeFromString<IpResponse>(r.bodyAsText()).ip.isNotBlank()); assertEquals("no-store", r.headers[HttpHeaders.CacheControl])
    }

    @Test fun perIpRateLimitReturns429WithRetryAfter() = withApi(Env(perIp = 2)) {
        assertEquals(HttpStatusCode.OK, allocate().status); assertEquals(HttpStatusCode.OK, allocate().status)
        val r = allocate(); assertEquals(HttpStatusCode.TooManyRequests, r.status); assertNotNull(r.headers[HttpHeaders.RetryAfter])
    }

    @Test fun adminRequiresTokenAndWorks() = withApi { env ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/v1/servers").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/api/v1/servers") { header(HttpHeaders.Authorization, "Bearer wrong") }.status)
        val adm = { b: HttpRequestBuilder -> b.header(HttpHeaders.Authorization, "Bearer $adminTokenForTests") }
        val l = client.get("/admin/api/v1/servers") { adm(this) }; assertEquals(HttpStatusCode.OK, l.status)
        assertEquals(HttpStatusCode.NoContent, client.patch("/admin/api/v1/servers/de-fra-1") { adm(this); contentType(ContentType.Application.Json); setBody("""{"status":"MAINTENANCE"}""") }.status)
        assertEquals(HttpStatusCode.ServiceUnavailable, allocate().status)
        assertEquals(HttpStatusCode.Created, client.post("/admin/api/v1/servers") { adm(this); contentType(ContentType.Application.Json); setBody(json.encodeToString(serverCreate("us-nyc-1", subnet = "10.66.5.0/24"))) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/admin/api/v1/servers") { adm(this); contentType(ContentType.Application.Json); setBody("""{"id":"x"}""") }.status)
    }

    @Test fun adminBruteForceIsRateLimited() = withApi {
        var last = HttpStatusCode.OK
        repeat(25) { last = client.get("/admin/api/v1/servers") { header(HttpHeaders.Authorization, "Bearer guess$it") }.status }
        assertEquals(HttpStatusCode.TooManyRequests, last)
    }

    @Test fun adminConsoleServedWithCsp() = withApi {
        val r = client.get("/admin"); assertEquals(HttpStatusCode.OK, r.status); assertTrue(r.headers["Content-Security-Policy"]!!.contains("default-src 'none'")); assertTrue(r.bodyAsText().contains("AuraVPN"))
    }

    @Test fun responsesNeverContainServerSecretsOrAdminToken() = withApi {
        val all = client.get("/api/v1/servers").bodyAsText() + client.get("/api/v1/health").bodyAsText() + allocate().bodyAsText()
        assertFalse(all.contains(adminTokenForTests)); assertFalse(all.contains("agentUrl")); assertFalse(all.contains("8443"))
    }

    @Test fun configRefusesWeakSecrets() {
        assertFailsWith<IllegalArgumentException> { testConfig().copy(adminToken = "short") }
        assertFailsWith<IllegalArgumentException> { testConfig().copy(agentSecret = ByteArray(8)) }
        assertFailsWith<IllegalStateException> { Config.fromEnv(emptyMap()) }
    }
}

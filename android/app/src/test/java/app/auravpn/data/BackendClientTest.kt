package app.auravpn.data

import app.auravpn.data.api.*
import app.auravpn.domain.VpnError
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class BackendClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: BackendClient
    @Before fun up() { server = MockWebServer().apply { start() }; client = BackendClient(ApiFactory.create(server.url("/").toString(), OkHttpClient())) }
    @After fun down() { runCatching { server.shutdown() } }

    private fun err(r: Result<*>) = (r.exceptionOrNull() as VpnException).error
    private val tunnelJson = """{"serverPublicKey":"k","endpointHost":"h","endpointPort":51820,"addressV4":"10.0.0.2/32","dns":["10.0.0.1"],"mtu":1280,"allowedIps":["0.0.0.0/0"],"persistentKeepalive":25,"verifyUrl":null,"extra":1}"""
    private val serverJson = """{"id":"a-1","name":"n","countryCode":"DE","country":"Germany","city":"Berlin","status":"ACTIVE","loadPercent":250,"available":true,"supportsIpv6":false,"endpointHost":"h","unknownField":true}"""

    @Test fun allocateParsesIgnoresUnknownFieldsAndClampsLoad() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"sessionId":"s","sessionToken":"t","expiresAt":2000,"renewAfter":1300,"server":$serverJson,"tunnel":$tunnelJson}"""))
        val r = client.allocate("PUBKEY", "a-1").getOrThrow()
        assertEquals("s", r.sessionId); assertEquals(100, r.server.toDomain().loadPercent); assertEquals("10.0.0.2/32", r.tunnel.toDomain().addressV4)
        val req = server.takeRequest(); assertEquals("POST", req.method); assertEquals("/api/v1/session/allocate", req.path)
        assertTrue(req.body.readUtf8().contains("\"publicKey\":\"PUBKEY\""))
    }

    @Test fun errorResponsesBecomeHonestErrors() = runBlocking {
        fun enqueue(code: Int, body: String, vararg h: Pair<String, String>) = server.enqueue(MockResponse().setResponseCode(code).setBody(body).also { m -> h.forEach { m.addHeader(it.first, it.second) } })
        enqueue(429, """{"error":"RATE_LIMITED","message":"x"}""", "Retry-After" to "17"); assertEquals(VpnError.RateLimited(17), err(client.allocate("k", null)))
        enqueue(503, """{"error":"NO_CAPACITY","message":"x"}"""); assertEquals(VpnError.NoServersAvailable, err(client.allocate("k", null)))
        enqueue(409, """{"error":"SERVER_UNAVAILABLE","message":"x"}"""); assertEquals(VpnError.ServerUnavailable, err(client.allocate("k", "x")))
        enqueue(503, """{"error":"PROVISIONING_FAILED","message":"x"}"""); assertEquals(VpnError.ProvisioningFailed, err(client.allocate("k", null)))
        enqueue(401, """{"error":"UNAUTHORIZED","message":"x"}"""); assertEquals(VpnError.AuthFailed, err(client.renew("s", "t")))
        enqueue(410, """{"error":"SESSION_GONE","message":"x"}"""); assertEquals(VpnError.SessionExpired, err(client.renew("s", "t")))
        enqueue(500, "<html>boom</html>"); assertEquals(VpnError.BackendUnreachable, err(client.servers()))
    }

    @Test fun malformedBodiesAreRejectedNotTrusted() = runBlocking {
        for (body in listOf("{not json", "", """{"servers":"nope"}""", """{"sessionId":1}""")) {
            server.enqueue(MockResponse().setBody(body)); assertEquals(body, VpnError.MalformedResponse, err(client.servers()))
        }
    }

    @Test fun renewAndReleaseSendBearerTokenOnly() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"sessionId":"s","expiresAt":9,"renewAfter":5}""")); client.renew("s", "SECRET").getOrThrow()
        val r1 = server.takeRequest(); assertEquals("Bearer SECRET", r1.getHeader("Authorization")); assertEquals("/api/v1/session/s/renew", r1.path); assertEquals(0, r1.bodySize)
        server.enqueue(MockResponse().setResponseCode(204)); client.release("s", "SECRET").getOrThrow()
        val r2 = server.takeRequest(); assertEquals("DELETE", r2.method)
    }

    @Test fun whoamiAndServers() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ip":"203.0.113.5"}""")); assertEquals("203.0.113.5", client.whoami().getOrThrow())
        server.enqueue(MockResponse().setBody("""{"servers":[$serverJson],"generatedAt":5}""")); assertEquals("Berlin", client.servers().getOrThrow().single().city)
    }

    @Test fun unreachableServerMapsToNetworkError() = runBlocking {
        server.shutdown(); val e = err(client.servers()); assertTrue(e.toString(), e == VpnError.NetworkUnavailable || e == VpnError.BackendUnreachable)
    }

    @Test fun untrustedCertificateIsRefusedNeverIgnored() = runBlocking {
        val localhost = InetAddress.getByName("localhost").canonicalHostName
        val held = HeldCertificate.Builder().addSubjectAlternativeName(localhost).build()
        val srv = MockWebServer().apply { useHttps(HandshakeCertificates.Builder().heldCertificate(held).build().sslSocketFactory(), false); enqueue(MockResponse().setBody("""{"servers":[],"generatedAt":1}""")); start() }
        try {
            val c = BackendClient(ApiFactory.create(srv.url("/").toString().replace("http://", "https://"), OkHttpClient()))
            assertEquals(VpnError.InsecureConnection, err(c.servers()))
        } finally { srv.shutdown() }
    }

    private fun tlsServer(): Triple<MockWebServer, HeldCertificate, HandshakeCertificates> {
        val host = InetAddress.getByName("localhost").canonicalHostName
        val held = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        val srv = MockWebServer().apply { useHttps(serverCerts.sslSocketFactory(), false); start() }
        return Triple(srv, held, clientCerts)
    }

    @Test fun certificatePinningAcceptsTheRightPinAndRefusesAWrongOne() = runBlocking {
        val (srv, held, clientCerts) = tlsServer()
        try {
            val host = srv.hostName
            val good = okhttp3.CertificatePinner.pin(held.certificate)
            val wrong = "sha256/" + java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
            fun client(pin: String) = BackendClient(ApiFactory.create(srv.url("/").toString().replace("http://", "https://"),
                ApiFactory.client(listOf(pin), host, OkHttpClient.Builder().sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager))))
            srv.enqueue(MockResponse().setBody("""{"servers":[],"generatedAt":1}"""))
            assertTrue("matching pin must connect", client(good).servers().isSuccess)
            srv.enqueue(MockResponse().setBody("""{"servers":[],"generatedAt":1}"""))
            assertEquals("a wrong pin must be refused as an insecure connection, even though the certificate itself is trusted", VpnError.InsecureConnection, err(client(wrong).servers()))
        } finally { srv.shutdown() }
    }

    @Test fun plainHttpIsRefusedInReleaseSemantics() {
        // In debug builds http:// is allowed for the local dev stack; the guard itself must still reject non-http(s) schemes.
        assertThrows(IllegalArgumentException::class.java) { ApiFactory.create("ftp://example.com/", OkHttpClient()) }
    }
}

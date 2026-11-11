package app.auravpn.agent

import app.auravpn.shared.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.util.Base64
import kotlin.test.*

class AgentTest {
    private val secret = ByteArray(32) { 5 }
    private val now = 1_800_000_000L
    private fun key(n: Int) = Base64.getEncoder().encodeToString(ByteArray(32) { (it + n).toByte() })
    private class Recorder(var exit: Int = 0, var stdout: String = "") : CommandRunner {
        val calls = mutableListOf<List<String>>()
        override fun run(args: List<String>): CommandResult { calls += args; return CommandResult(exit, stdout, "") }
    }
    private fun store() = PeerStore(Files.createTempDirectory("agent").resolve("peers.json").toFile())

    @Test fun commandsAreBuiltAsArgumentVectorsWithoutShell() {
        val r = Recorder(); val wg = WireGuardController("wg0", r)
        wg.addPeer(key(1), listOf("10.66.1.2/32", "fd00::2/128")); wg.removePeer(key(1))
        assertEquals(listOf("wg", "set", "wg0", "peer", key(1), "allowed-ips", "10.66.1.2/32,fd00::2/128"), r.calls[0])
        assertEquals(listOf("wg", "set", "wg0", "peer", key(1), "remove"), r.calls[1])
    }

    @Test fun malformedInputNeverReachesTheCommandRunner() {
        val r = Recorder(); val wg = WireGuardController("wg0", r)
        for (k in listOf("; rm -rf /", "a b", "", key(1) + "\n", "$(id)")) assertFailsWith<IllegalArgumentException> { wg.addPeer(k, listOf("10.0.0.2/32")) }
        for (ip in listOf(listOf("0.0.0.0/0"), listOf("10.0.0.2/24"), listOf("10.0.0.2/32;reboot"), listOf("999.1.1.1/32"), emptyList(), listOf("10.0.0.2/32", "10.0.0.3/32", "10.0.0.4/32"))) assertFailsWith<IllegalArgumentException> { wg.addPeer(key(1), ip) }
        assertFailsWith<IllegalArgumentException> { WireGuardController("wg0; id", r) }
        assertTrue(r.calls.isEmpty())
    }

    @Test fun failingWgSurfaces() {
        val wg = WireGuardController("wg0", Recorder(exit = 1)); assertFailsWith<AgentException> { wg.addPeer(key(1), listOf("10.0.0.2/32")) }
    }

    @Test fun statusParsesDump() {
        val dump = "PRIV\tPUB\t51820\toff\n${key(1)}\t(none)\t1.2.3.4:5\t10.66.1.2/32\t1700000000\t100\t200\t25\n${key(2)}\t(none)\t(none)\t10.66.1.3/32\t0\t0\t0\t25\n"
        val s = WireGuardController("wg0", Recorder(stdout = dump)).status()
        assertTrue(s.interfaceUp); assertEquals(2, s.peerCount); assertEquals(PeerStat(key(1), 1700000000, 100, 200), s.peers[0])
        assertFalse(WireGuardController("wg0", Recorder(exit = 1)).status().interfaceUp)
    }

    private fun signed(method: String, uri: String, body: String, ts: Long = now) = AgentAuth.sign(secret, method, uri, ts, body.toByteArray())
    private fun withAgent(rec: Recorder = Recorder(), store: PeerStore = store(), block: suspend ApplicationTestBuilder.(Recorder, PeerStore) -> Unit) = testApplication {
        application { agentModule(WireGuardController("wg0", rec), store, secret) { now } }
        block(rec, store)
    }

    @Test fun unauthenticatedOrTamperedRequestsAreRejected() = withAgent { rec, _ ->
        val body = Json.encodeToString(AddPeerRequest(key(1), listOf("10.66.1.2/32")))
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/peers") { setBody(body) }.status)
        val ts = now.toString()
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/peers") { header(AgentAuth.HEADER_TS, ts); header(AgentAuth.HEADER_SIG, signed("POST", "/v1/peers", "other")); setBody(body) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/peers") { header(AgentAuth.HEADER_TS, (now - 120).toString()); header(AgentAuth.HEADER_SIG, signed("POST", "/v1/peers", body, now - 120)); setBody(body) }.status) // replay window
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/status").status)
        assertTrue(rec.calls.isEmpty())
    }

    @Test fun addRemoveStatusWithValidSignature() = withAgent(Recorder(stdout = "P\tK\t1\toff\n")) { rec, store ->
        val body = Json.encodeToString(AddPeerRequest(key(1), listOf("10.66.1.2/32")))
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/peers") { header(AgentAuth.HEADER_TS, now.toString()); header(AgentAuth.HEADER_SIG, signed("POST", "/v1/peers", body)); contentType(ContentType.Application.Json); setBody(body) }.status)
        assertEquals(setOf(key(1)), store.all().keys)
        val uri = "/v1/peers?key=" + java.net.URLEncoder.encode(key(1), "UTF-8")
        assertEquals(HttpStatusCode.NoContent, client.delete(uri) { header(AgentAuth.HEADER_TS, now.toString()); header(AgentAuth.HEADER_SIG, signed("DELETE", uri, "")) }.status)
        assertTrue(store.all().isEmpty())
        val st = client.get("/v1/status") { header(AgentAuth.HEADER_TS, now.toString()); header(AgentAuth.HEADER_SIG, signed("GET", "/v1/status", "")) }
        assertEquals(HttpStatusCode.OK, st.status); assertTrue(st.bodyAsText().contains("interfaceUp"))
        assertEquals(2, rec.calls.count { it[1] == "set" })
    }

    @Test fun duplicateAddressForAnotherKeyIsRefused() = withAgent { rec, _ ->
        suspend fun add(k: String, ip: String) = Json.encodeToString(AddPeerRequest(k, listOf(ip))).let { b -> client.post("/v1/peers") { header(AgentAuth.HEADER_TS, now.toString()); header(AgentAuth.HEADER_SIG, signed("POST", "/v1/peers", b)); contentType(ContentType.Application.Json); setBody(b) }.status }
        assertEquals(HttpStatusCode.NoContent, add(key(1), "10.66.1.2/32"))
        assertEquals(HttpStatusCode.Conflict, add(key(2), "10.66.1.2/32"))
        assertEquals(HttpStatusCode.NoContent, add(key(1), "10.66.1.2/32")) // same key may be re-added (idempotent)
        assertEquals(2, rec.calls.size)
    }

    @Test fun invalidBodyIs400() = withAgent { rec, _ ->
        val body = """{"publicKey":"x","allowedIps":["0.0.0.0/0"]}"""
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/peers") { header(AgentAuth.HEADER_TS, now.toString()); header(AgentAuth.HEADER_SIG, signed("POST", "/v1/peers", body)); contentType(ContentType.Application.Json); setBody(body) }.status)
        assertTrue(rec.calls.isEmpty())
    }

    @Test fun peersSurviveRestart() {
        val dir = Files.createTempDirectory("agent").resolve("peers.json").toFile()
        PeerStore(dir).apply { put(key(1), listOf("10.66.1.2/32")); put(key(2), listOf("10.66.1.3/32")); remove(key(2)) }
        val rec = Recorder(); restorePeers(WireGuardController("wg0", rec), PeerStore(dir))
        assertEquals(1, rec.calls.size); assertEquals(key(1), rec.calls[0][4])
    }

    @Test fun shortSecretRefused() { assertFailsWith<IllegalArgumentException> { testApplication { application { agentModule(WireGuardController("wg0", Recorder()), store(), ByteArray(4)) } ; client.get("/v1/status") } } }
}

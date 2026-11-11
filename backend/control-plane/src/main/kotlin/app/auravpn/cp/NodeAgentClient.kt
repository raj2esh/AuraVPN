package app.auravpn.cp

import app.auravpn.shared.*
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URLEncoder

class AgentException(message: String) : Exception(message)

interface NodeAgentClient {
    suspend fun addPeer(server: ServerRow, req: AddPeerRequest)
    /** Idempotent: removing an unknown peer succeeds. */
    suspend fun removePeer(server: ServerRow, publicKey: String)
    suspend fun status(server: ServerRow): AgentStatus
}

/** Talks to a node agent over HTTP(S) with HMAC-signed requests. Production must use TLS or a private management network. */
class KtorNodeAgentClient(private val secret: ByteArray, private val clock: () -> Long = { System.currentTimeMillis() / 1000 }) : NodeAgentClient {
    private val json = Json { ignoreUnknownKeys = true }
    private val http = HttpClient(CIO) {
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) { requestTimeoutMillis = 5_000; connectTimeoutMillis = 3_000 }
        expectSuccess = false
    }

    private suspend fun call(server: ServerRow, method: HttpMethod, pathAndQuery: String, body: String? = null): String {
        val bytes = body?.toByteArray() ?: ByteArray(0)
        val ts = clock()
        val resp = http.request(server.agentUrl.trimEnd('/') + pathAndQuery) {
            this.method = method
            header(AgentAuth.HEADER_TS, ts.toString()); header(AgentAuth.HEADER_SIG, AgentAuth.sign(secret, method.value, pathAndQuery, ts, bytes))
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        val text = resp.bodyAsText()
        if (!resp.status.isSuccess()) throw AgentException("agent ${server.id} answered ${resp.status.value}")
        return text
    }

    override suspend fun addPeer(server: ServerRow, req: AddPeerRequest) { call(server, HttpMethod.Post, "/v1/peers", json.encodeToString(req)) }
    override suspend fun removePeer(server: ServerRow, publicKey: String) { call(server, HttpMethod.Delete, "/v1/peers?key=" + URLEncoder.encode(publicKey, "UTF-8")) }
    override suspend fun status(server: ServerRow): AgentStatus = json.decodeFromString(call(server, HttpMethod.Get, "/v1/status"))
}

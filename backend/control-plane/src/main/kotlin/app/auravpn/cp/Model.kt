package app.auravpn.cp

import java.util.UUID

enum class ServerStatus { ACTIVE, MAINTENANCE, DISABLED }

data class ServerRow(
    val id: String, val name: String, val countryCode: String, val country: String, val city: String,
    val endpointHost: String, val endpointPort: Int, val publicKey: String, val subnetV4: String, val subnetV6: String?,
    val dnsServers: List<String>, val mtu: Int, val capacity: Int, val status: ServerStatus, val agentUrl: String,
    val supportsIpv6: Boolean, val probeUrl: String?, val verifyUrl: String?, val healthy: Boolean, val lastHealthAt: Long?, val reportedPeers: Int?, val createdAt: Long,
)

data class SessionRow(
    val id: UUID, val serverId: String, val clientPublicKey: String, val tokenHash: ByteArray,
    val ipv4: String, val ipv6: String?, val createdAt: Long, val expiresAt: Long, val revokedAt: Long?, val revokeReason: String?,
)

data class Candidate(val server: ServerRow, val activeSessions: Int)

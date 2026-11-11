package app.auravpn.shared

import kotlinx.serialization.Serializable
import java.math.BigInteger
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** WireGuard keys are 32 bytes in standard base64 (44 chars, canonical). */
object WireGuardKey {
    fun isValid(b64: String): Boolean {
        if (b64.length != 44 || !b64.endsWith("=")) return false
        val raw = try { Base64.getDecoder().decode(b64) } catch (e: IllegalArgumentException) { return false }
        if (raw.size != 32) return false
        if (Base64.getEncoder().encodeToString(raw) != b64) return false // reject non-canonical encodings
        return raw.any { it.toInt() != 0 }                              // all-zero is never a valid peer key
    }
}

/** IPv4 subnet helper. Host .1 is reserved for the server; clients get .2 .. broadcast-1. */
class Ipv4Subnet private constructor(val base: Long, val prefix: Int) {
    val size: Long get() = 1L shl (32 - prefix)
    /** Number of client addresses: everything except network, server (.1) and broadcast. */
    val clientCapacity: Int get() = (size - 3).coerceAtLeast(0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    fun clientAddress(index: Int): String {
        require(index in 0 until clientCapacity) { "index out of range" }
        return toDotted(base + 2 + index)
    }
    fun indexOf(address: String): Int? {
        val v = parseV4(address) ?: return null
        val i = v - base - 2
        return if (i in 0 until clientCapacity) i.toInt() else null
    }
    fun serverAddress(): String = toDotted(base + 1)
    /** Lowest index not present in [used], or null when the subnet is full. */
    fun firstFree(used: Set<Int>): Int? {
        for (i in 0 until clientCapacity) if (i !in used) return i
        return null
    }
    override fun toString() = "${toDotted(base)}/$prefix"

    companion object {
        fun parse(cidr: String): Ipv4Subnet? {
            val parts = cidr.split('/')
            if (parts.size != 2) return null
            val p = parts[1].toIntOrNull() ?: return null
            if (p !in 8..29) return null // /30 and smaller cannot host clients; /8 or larger is unreasonable
            val a = parseV4(parts[0]) ?: return null
            val mask = (0xFFFFFFFFL shl (32 - p)) and 0xFFFFFFFFL
            if (a and mask != a) return null // host bits set
            return Ipv4Subnet(a, p)
        }
        fun parseV4(s: String): Long? {
            val o = s.split('.')
            if (o.size != 4) return null
            var v = 0L
            for (x in o) { val n = x.toIntOrNull() ?: return null; if (n !in 0..255 || x != n.toString()) return null; v = v * 256 + n }
            return v
        }
        fun toDotted(v: Long) = "${(v shr 24) and 255}.${(v shr 16) and 255}.${(v shr 8) and 255}.${v and 255}"
    }
}

/** /64 IPv6 subnet; client address = prefix + (index + 2). */
class Ipv6Subnet private constructor(private val base: BigInteger) {
    fun clientAddress(index: Int): String {
        require(index >= 0)
        val v = base + BigInteger.valueOf(index + 2L)
        val bytes = v.toByteArray().let { b -> ByteArray(16).also { out -> val src = if (b.size > 16) b.copyOfRange(b.size - 16, b.size) else b; System.arraycopy(src, 0, out, 16 - src.size, src.size) } }
        return InetAddress.getByAddress(bytes).hostAddress.let { compress(it) }
    }
    private fun compress(a: String) = a
    override fun toString() = base.toString(16)

    companion object {
        fun parse(cidr: String): Ipv6Subnet? {
            val parts = cidr.split('/')
            if (parts.size != 2 || parts[1] != "64" || !parts[0].contains(':')) return null
            val addr = try { InetAddress.getByName(parts[0]) } catch (e: Exception) { return null }
            if (addr.address.size != 16) return null
            val v = BigInteger(1, addr.address)
            if (v.and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)) != BigInteger.ZERO) return null
            return Ipv6Subnet(v)
        }
    }
}

/** HMAC request signing between the control plane and node agents (use only over TLS or a private management network). */
object AgentAuth {
    const val MAX_SKEW_SECONDS = 60L
    const val HEADER_TS = "X-Aura-Timestamp"
    const val HEADER_SIG = "X-Aura-Signature"

    fun sign(secret: ByteArray, method: String, path: String, timestamp: Long, body: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256"); mac.init(SecretKeySpec(secret, "HmacSHA256"))
        mac.update("${method.uppercase()}\n$path\n$timestamp\n".toByteArray())
        mac.update(MessageDigest.getInstance("SHA-256").digest(body))
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }

    fun verify(secret: ByteArray, method: String, path: String, timestampHeader: String?, signatureHeader: String?, body: ByteArray, nowSeconds: Long): Boolean {
        val ts = timestampHeader?.toLongOrNull() ?: return false
        if (kotlin.math.abs(nowSeconds - ts) > MAX_SKEW_SECONDS) return false
        val sig = signatureHeader ?: return false
        val expected = sign(secret, method, path, ts, body)
        return MessageDigest.isEqual(expected.toByteArray(), sig.lowercase().toByteArray()) // constant time
    }
}

// ------------------------------------------------------------------ control-plane <-> client contracts

@Serializable data class ErrorBody(val error: String, val message: String)

@Serializable data class ServerInfo(
    val id: String, val name: String, val countryCode: String, val country: String, val city: String,
    val status: String, val loadPercent: Int, val available: Boolean, val supportsIpv6: Boolean,
    /** Where the client should probe latency (UDP endpoint host). Latency is always measured by the client. */
    val endpointHost: String,
    /** Optional HTTPS URL on the node the client may GET to measure round-trip time. Null = latency unavailable. */
    val probeUrl: String? = null,
)

@Serializable data class ServerList(val servers: List<ServerInfo>, val generatedAt: Long)

@Serializable data class AllocateRequest(val publicKey: String, val serverId: String? = null)

@Serializable data class TunnelConfig(
    val serverPublicKey: String, val endpointHost: String, val endpointPort: Int,
    val addressV4: String, val addressV6: String? = null,
    val dns: List<String>, val mtu: Int, val allowedIps: List<String>, val persistentKeepalive: Int,
    /** Optional URL the app GETs *through the tunnel* to prove traffic flows. Null = use the control plane's /api/v1/whoami. */
    val verifyUrl: String? = null,
)

@Serializable data class AllocateResponse(
    val sessionId: String, val sessionToken: String, val expiresAt: Long, val renewAfter: Long,
    val server: ServerInfo, val tunnel: TunnelConfig,
)

@Serializable data class RenewResponse(val sessionId: String, val expiresAt: Long, val renewAfter: Long)
@Serializable data class SessionStatus(val sessionId: String, val state: String, val expiresAt: Long)
@Serializable data class IpResponse(val ip: String)
@Serializable data class HealthResponse(val status: String, val serversAvailable: Int, val version: String)

// ------------------------------------------------------------------ node agent contracts

@Serializable data class AddPeerRequest(val publicKey: String, val allowedIps: List<String>)
@Serializable data class PeerStat(val publicKey: String, val latestHandshake: Long, val rxBytes: Long, val txBytes: Long)
@Serializable data class AgentStatus(val interfaceUp: Boolean, val peerCount: Int, val peers: List<PeerStat>, val agentVersion: String)

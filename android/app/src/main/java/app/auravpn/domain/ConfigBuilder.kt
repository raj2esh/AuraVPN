package app.auravpn.domain

import com.wireguard.config.Config
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import com.wireguard.crypto.Key
import java.net.InetAddress

/**
 * Builds the WireGuard configuration from a backend response. Routing is decided HERE, not by the server:
 * all IPv4 and all IPv6 traffic is routed into the tunnel (IPv6 that the node cannot carry is dropped, never leaked),
 * and DNS must be an explicit tunnel resolver. A response that would weaken this is rejected.
 */
object ConfigBuilder {
    private val dnsLiteral = Regex("^([0-9]{1,3}\\.){3}[0-9]{1,3}$|^[0-9a-fA-F:]+$")
    private val hostRegex = Regex("^[A-Za-z0-9.-]{1,253}$")

    fun build(privateKeyBase64: String, t: TunnelParams): Result<Config> = runCatching {
        require(hostRegex.matches(t.endpointHost)) { "bad endpoint host" }
        require(t.endpointPort in 1..65535) { "bad endpoint port" }
        require(t.mtu in 1280..1500) { "bad mtu" }
        require(t.dns.isNotEmpty() && t.dns.all { dnsLiteral.matches(it) }) { "dns must be explicit IP addresses" }
        require(t.keepalive in 0..120) { "bad keepalive" }
        Key.fromBase64(t.serverPublicKey)  // throws if not a valid 32-byte key
        val iface = Interface.Builder().parsePrivateKey(privateKeyBase64).addAddress(InetNetwork.parse(t.addressV4))
        t.addressV6?.let { iface.addAddress(InetNetwork.parse(it)) }
        t.dns.forEach { iface.addDnsServer(InetAddress.getByName(it)) }
        iface.setMtu(t.mtu)
        val peer = Peer.Builder().parsePublicKey(t.serverPublicKey).parseEndpoint("${t.endpointHost}:${t.endpointPort}")
            .addAllowedIp(InetNetwork.parse("0.0.0.0/0")).addAllowedIp(InetNetwork.parse("::/0"))
        if (t.keepalive > 0) peer.setPersistentKeepalive(t.keepalive)
        Config.Builder().setInterface(iface.build()).addPeer(peer.build()).build()
    }.recoverCatching { throw ConfigRejected(it.message ?: "invalid") }

    class ConfigRejected(message: String) : Exception(message)
}

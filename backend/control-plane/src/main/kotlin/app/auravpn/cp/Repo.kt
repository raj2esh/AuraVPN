package app.auravpn.cp

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource

object Database {
    fun connect(url: String, user: String, password: String, maxPool: Int = 10): HikariDataSource {
        val cfg = HikariConfig().apply { jdbcUrl = url; username = user; this.password = password; maximumPoolSize = maxPool; isAutoCommit = true }
        val ds = HikariDataSource(cfg)
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate()
        return ds
    }
}

/** Plain JDBC repository. Every statement is parameterised; no string-built SQL. */
class Repo(private val ds: DataSource) {
    fun <T> tx(block: (Connection) -> T): T = ds.connection.use { c ->
        c.autoCommit = false
        try { val r = block(c); c.commit(); r } catch (e: Throwable) { c.rollback(); throw e } finally { c.autoCommit = true }
    }

    private fun ResultSet.server() = ServerRow(
        getString("id"), getString("name"), getString("country_code"), getString("country"), getString("city"),
        getString("endpoint_host"), getInt("endpoint_port"), getString("public_key"), getString("subnet_v4"), getString("subnet_v6"),
        getString("dns_servers").split(',').filter { it.isNotBlank() }, getInt("mtu"), getInt("capacity"),
        ServerStatus.valueOf(getString("status")), getString("agent_url"), getBoolean("supports_ipv6"), getString("probe_url"), getString("verify_url"), getBoolean("healthy"),
        getLong("last_health_at").takeIf { !wasNull() }, getInt("reported_peers").takeIf { !wasNull() }, getLong("created_at"),
    )

    private fun ResultSet.session() = SessionRow(
        UUID.fromString(getString("id")), getString("server_id"), getString("client_public_key"), getBytes("token_hash"),
        getString("ipv4"), getString("ipv6"), getLong("created_at"), getLong("expires_at"),
        getLong("revoked_at").takeIf { !wasNull() }, getString("revoke_reason"),
    )

    // ---------------------------------------------------------------- servers
    fun insertServer(c: Connection, s: ServerRow) {
        c.prepareStatement("""INSERT INTO server_node (id,name,country_code,country,city,endpoint_host,endpoint_port,public_key,subnet_v4,subnet_v6,dns_servers,mtu,capacity,status,agent_url,supports_ipv6,probe_url,verify_url,healthy,last_health_at,reported_peers,created_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""").use { p ->
            var i = 1
            p.setString(i++, s.id); p.setString(i++, s.name); p.setString(i++, s.countryCode); p.setString(i++, s.country); p.setString(i++, s.city)
            p.setString(i++, s.endpointHost); p.setInt(i++, s.endpointPort); p.setString(i++, s.publicKey); p.setString(i++, s.subnetV4); p.setString(i++, s.subnetV6)
            p.setString(i++, s.dnsServers.joinToString(",")); p.setInt(i++, s.mtu); p.setInt(i++, s.capacity); p.setString(i++, s.status.name); p.setString(i++, s.agentUrl)
            p.setBoolean(i++, s.supportsIpv6); p.setString(i++, s.probeUrl); p.setString(i++, s.verifyUrl); p.setBoolean(i++, s.healthy); p.setObject(i++, s.lastHealthAt); p.setObject(i++, s.reportedPeers); p.setLong(i, s.createdAt)
            p.executeUpdate()
        }
    }

    fun listServers(c: Connection): List<ServerRow> =
        c.prepareStatement("SELECT * FROM server_node ORDER BY id").use { p -> p.executeQuery().use { r -> buildList { while (r.next()) add(r.server()) } } }

    fun getServer(c: Connection, id: String, lock: Boolean = false): ServerRow? =
        c.prepareStatement("SELECT * FROM server_node WHERE id = ?" + if (lock) " FOR UPDATE" else "").use { p ->
            p.setString(1, id); p.executeQuery().use { r -> if (r.next()) r.server() else null }
        }

    fun updateServer(c: Connection, id: String, status: ServerStatus?, capacity: Int?, name: String?): Boolean {
        val sets = mutableListOf<String>(); val args = mutableListOf<Any>()
        status?.let { sets += "status = ?"; args += it.name }; capacity?.let { sets += "capacity = ?"; args += it }; name?.let { sets += "name = ?"; args += it }
        if (sets.isEmpty()) return getServer(c, id) != null
        return c.prepareStatement("UPDATE server_node SET ${sets.joinToString()} WHERE id = ?").use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }; p.setString(args.size + 1, id); p.executeUpdate() == 1
        }
    }

    fun recordHealth(c: Connection, id: String, healthy: Boolean, nowSeconds: Long, peers: Int?) {
        c.prepareStatement(if (healthy) "UPDATE server_node SET healthy = TRUE, last_health_at = ?, reported_peers = ? WHERE id = ?" else "UPDATE server_node SET healthy = FALSE WHERE id = ?").use { p ->
            if (healthy) { p.setLong(1, nowSeconds); p.setObject(2, peers); p.setString(3, id) } else p.setString(1, id)
            p.executeUpdate()
        }
    }

    fun candidates(c: Connection): List<Candidate> {
        val counts = HashMap<String, Int>()
        c.prepareStatement("SELECT server_id, COUNT(*) AS n FROM vpn_session WHERE revoked_at IS NULL GROUP BY server_id").use { p -> p.executeQuery().use { r -> while (r.next()) counts[r.getString("server_id")] = r.getInt("n") } }
        return listServers(c).map { Candidate(it, counts[it.id] ?: 0) }
    }

    // ---------------------------------------------------------------- sessions
    fun activeIpv4Indexes(c: Connection, serverId: String, subnet: app.auravpn.shared.Ipv4Subnet): Set<Int> =
        c.prepareStatement("SELECT ipv4 FROM vpn_session WHERE server_id = ? AND revoked_at IS NULL").use { p ->
            p.setString(1, serverId); p.executeQuery().use { r -> buildSet { while (r.next()) subnet.indexOf(r.getString(1))?.let { add(it) } } }
        }

    fun insertSession(c: Connection, s: SessionRow) {
        c.prepareStatement("INSERT INTO vpn_session (id,server_id,client_public_key,token_hash,ipv4,ipv6,created_at,expires_at) VALUES (?,?,?,?,?,?,?,?)").use { p ->
            p.setObject(1, s.id); p.setString(2, s.serverId); p.setString(3, s.clientPublicKey); p.setBytes(4, s.tokenHash); p.setString(5, s.ipv4)
            p.setString(6, s.ipv6); p.setLong(7, s.createdAt); p.setLong(8, s.expiresAt); p.executeUpdate()
        }
    }

    fun findActiveByKey(c: Connection, serverId: String, key: String): SessionRow? =
        c.prepareStatement("SELECT * FROM vpn_session WHERE server_id = ? AND client_public_key = ? AND revoked_at IS NULL").use { p ->
            p.setString(1, serverId); p.setString(2, key); p.executeQuery().use { r -> if (r.next()) r.session() else null }
        }

    fun getSession(c: Connection, id: UUID): SessionRow? =
        c.prepareStatement("SELECT * FROM vpn_session WHERE id = ?").use { p -> p.setObject(1, id); p.executeQuery().use { r -> if (r.next()) r.session() else null } }

    fun reuseSession(c: Connection, id: UUID, tokenHash: ByteArray, expiresAt: Long) {
        c.prepareStatement("UPDATE vpn_session SET token_hash = ?, expires_at = ? WHERE id = ? AND revoked_at IS NULL").use { p -> p.setBytes(1, tokenHash); p.setLong(2, expiresAt); p.setObject(3, id); p.executeUpdate() }
    }

    fun setExpiry(c: Connection, id: UUID, expiresAt: Long): Boolean =
        c.prepareStatement("UPDATE vpn_session SET expires_at = ? WHERE id = ? AND revoked_at IS NULL").use { p -> p.setLong(1, expiresAt); p.setObject(2, id); p.executeUpdate() == 1 }

    fun markRevoked(c: Connection, id: UUID, nowSeconds: Long, reason: String): Boolean =
        c.prepareStatement("UPDATE vpn_session SET revoked_at = ?, revoke_reason = ? WHERE id = ? AND revoked_at IS NULL").use { p -> p.setLong(1, nowSeconds); p.setString(2, reason); p.setObject(3, id); p.executeUpdate() == 1 }

    fun dueSessions(c: Connection, nowSeconds: Long, limit: Int = 200): List<SessionRow> =
        c.prepareStatement("SELECT * FROM vpn_session WHERE revoked_at IS NULL AND expires_at <= ? ORDER BY expires_at LIMIT ?").use { p ->
            p.setLong(1, nowSeconds); p.setInt(2, limit); p.executeQuery().use { r -> buildList { while (r.next()) add(r.session()) } }
        }

    fun purgeRevoked(c: Connection, olderThanSeconds: Long): Int =
        c.prepareStatement("DELETE FROM vpn_session WHERE revoked_at IS NOT NULL AND revoked_at < ?").use { p -> p.setLong(1, olderThanSeconds); p.executeUpdate() }

    fun sessionCounts(c: Connection): Map<String, Int> =
        c.prepareStatement("SELECT server_id, COUNT(*) AS n FROM vpn_session WHERE revoked_at IS NULL GROUP BY server_id").use { p -> p.executeQuery().use { r -> buildMap { while (r.next()) put(r.getString(1), r.getInt(2)) } } }

    fun allActive(c: Connection, serverId: String): List<SessionRow> =
        c.prepareStatement("SELECT * FROM vpn_session WHERE server_id = ? AND revoked_at IS NULL").use { p -> p.setString(1, serverId); p.executeQuery().use { r -> buildList { while (r.next()) add(r.session()) } } }
}

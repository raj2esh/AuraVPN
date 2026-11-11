package app.auravpn.cp

data class Config(
    val port: Int = 8080,
    val dbUrl: String,
    val dbUser: String,
    val dbPassword: String,
    val adminToken: String,
    val agentSecret: ByteArray,
    val sessionTtlSeconds: Long = 900,
    val maxSessionLifetimeSeconds: Long = 24 * 3600,
    val healthIntervalSeconds: Long = 15,
    val healthStaleSeconds: Long = 60,
    val allocationsPerIpPerMinute: Int = 6,
    val allocationsPerKeyPer10Min: Int = 10,
    /** Honour X-Forwarded-For only when running behind a trusted reverse proxy. */
    val trustProxy: Boolean = false,
    val revokedRetentionSeconds: Long = 24 * 3600,
) {
    init {
        require(adminToken.length >= 32) { "ADMIN_TOKEN must be at least 32 characters" }
        require(agentSecret.size >= 32) { "AGENT_SHARED_SECRET must be at least 32 bytes" }
        require(sessionTtlSeconds in 60..86_400) { "session TTL out of range" }
    }

    companion object {
        fun fromEnv(env: Map<String, String>): Config {
            fun req(k: String) = env[k]?.takeIf { it.isNotBlank() } ?: error("missing required environment variable $k")
            return Config(
                port = env["PORT"]?.toInt() ?: 8080,
                dbUrl = req("DATABASE_URL"), dbUser = req("DB_USER"), dbPassword = req("DB_PASSWORD"),
                adminToken = req("ADMIN_TOKEN"), agentSecret = req("AGENT_SHARED_SECRET").toByteArray(),
                sessionTtlSeconds = env["SESSION_TTL_SECONDS"]?.toLong() ?: 900,
                trustProxy = env["TRUST_PROXY"] == "true",
            )
        }
    }
}

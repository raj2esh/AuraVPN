package app.auravpn.domain

data class RankedServer(val server: Server, val latencyMs: Int?, val favorite: Boolean, val recent: Boolean) {
    /** Lower is better. Unknown latency is assumed poor but not disqualifying; load adds a penalty. */
    val score: Int get() = (latencyMs ?: 400) + server.loadPercent * 3
}

object ServerRanking {
    fun rank(servers: List<Server>, latency: Map<String, Int?>, favorites: Set<String>, recents: List<String>): List<RankedServer> =
        servers.map { RankedServer(it, latency[it.id], it.id in favorites, it.id in recents) }
            .sortedWith(compareByDescending<RankedServer> { it.server.available }.thenBy { it.score }.thenBy { it.server.name })

    /** Best connectable server overall; null if nothing is available (never returns an unavailable server). */
    fun recommended(ranked: List<RankedServer>): RankedServer? = ranked.firstOrNull { it.server.available }

    /** Lowest measured latency among available servers; null if nothing could be measured. */
    fun nearest(ranked: List<RankedServer>): RankedServer? = ranked.filter { it.server.available && it.latencyMs != null }.minByOrNull { it.latencyMs!! }

    fun search(ranked: List<RankedServer>, query: String): List<RankedServer> {
        val q = query.trim().lowercase()
        return if (q.isEmpty()) ranked else ranked.filter { r -> listOf(r.server.country, r.server.city, r.server.name, r.server.countryCode).any { it.lowercase().contains(q) } }
    }

    /** Regional-indicator flag emoji from an ISO country code (display only). */
    fun flag(countryCode: String): String =
        if (countryCode.length != 2 || !countryCode.all { it in 'A'..'Z' }) "🌐" else String(Character.toChars(0x1F1E6 + (countryCode[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (countryCode[1] - 'A')))
}

package app.auravpn.cp

import app.auravpn.shared.Ipv4Subnet

/** Pure server-selection rules (no I/O) so they can be unit tested exhaustively. */
object ServerSelector {
    fun effectiveCapacity(s: ServerRow): Int = minOf(s.capacity, Ipv4Subnet.parse(s.subnetV4)?.clientCapacity ?: 0)

    fun loadPercent(c: Candidate): Int {
        val cap = effectiveCapacity(c.server)
        return if (cap <= 0) 100 else (c.activeSessions * 100 / cap).coerceIn(0, 100)
    }

    /** A server is offered only when it is ACTIVE, has reported healthy recently, and has a free slot. */
    fun isAvailable(c: Candidate, nowSeconds: Long, staleAfterSeconds: Long): Boolean {
        val s = c.server
        if (s.status != ServerStatus.ACTIVE || !s.healthy) return false
        val seen = s.lastHealthAt ?: return false
        if (nowSeconds - seen > staleAfterSeconds) return false
        return c.activeSessions < effectiveCapacity(s)
    }

    /**
     * An explicitly requested server is honoured or refused (never silently swapped). Without a preference
     * the least loaded available server wins; ties go to the one with more free slots, then the lower id.
     */
    fun pick(cands: List<Candidate>, preferredId: String?, nowSeconds: Long, staleAfterSeconds: Long): Candidate? {
        if (preferredId != null) return cands.firstOrNull { it.server.id == preferredId }?.takeIf { isAvailable(it, nowSeconds, staleAfterSeconds) }
        return cands.filter { isAvailable(it, nowSeconds, staleAfterSeconds) }
            .sortedWith(compareBy<Candidate> { loadPercent(it) }.thenByDescending { effectiveCapacity(it.server) - it.activeSessions }.thenBy { it.server.id })
            .firstOrNull()
    }
}

/** Token bucket keyed by an arbitrary string; in-memory only (nothing identifying is persisted). */
class RateLimiter(private val capacity: Int, private val windowSeconds: Long, private val clock: () -> Long) {
    private data class Bucket(var tokens: Double, var last: Long)
    private val buckets = HashMap<String, Bucket>()

    /** Returns 0 if allowed, otherwise seconds to wait. */
    @Synchronized fun tryAcquire(key: String): Long {
        val now = clock()
        if (buckets.size > 50_000) buckets.entries.removeIf { now - it.value.last > windowSeconds * 2 }
        val b = buckets.getOrPut(key) { Bucket(capacity.toDouble(), now) }
        b.tokens = minOf(capacity.toDouble(), b.tokens + (now - b.last).toDouble() * capacity / windowSeconds)
        b.last = now
        if (b.tokens >= 1.0) { b.tokens -= 1.0; return 0 }
        return (((1.0 - b.tokens) * windowSeconds / capacity).toLong() + 1)
    }
}

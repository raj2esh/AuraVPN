package app.auravpn.domain

import kotlin.random.Random

sealed interface ReconnectDecision {
    data class RetryAfter(val delayMs: Long) : ReconnectDecision
    /** Wait for the OS to report a usable network; no timers or polling (saves battery). */
    data object WaitForNetwork : ReconnectDecision
    data class GiveUp(val error: VpnError) : ReconnectDecision
}

/** Exponential backoff with jitter and a hard attempt cap, so a dead server or tunnel can never cause a retry storm. */
class ReconnectPolicy(
    private val maxAttempts: Int = 6, private val baseMs: Long = 2_000, private val capMs: Long = 30_000, private val jitter: Double = 0.2,
    private val random: Random = Random.Default,
) {
    fun backoffMs(attempt: Int): Long {
        require(attempt >= 1)
        val exp = (baseMs shl (attempt - 1).coerceAtMost(10)).coerceAtMost(capMs)
        val j = (exp * jitter * (random.nextDouble() * 2 - 1)).toLong()
        return (exp + j).coerceIn(baseMs / 2, capMs + (capMs * jitter).toLong())
    }

    /**
     * @param attempt the attempt about to be made (1-based)
     * @param userWantsConnection false after an explicit disconnect: never reconnect against the user's wish
     * @param autoReconnect the user's setting
     */
    fun decide(error: VpnError, attempt: Int, userWantsConnection: Boolean, autoReconnect: Boolean, networkAvailable: Boolean): ReconnectDecision {
        if (!userWantsConnection) return ReconnectDecision.GiveUp(error)
        if (!autoReconnect) return ReconnectDecision.GiveUp(error)
        if (!error.retryable) return ReconnectDecision.GiveUp(error)
        if (!networkAvailable) return ReconnectDecision.WaitForNetwork
        if (attempt > maxAttempts) return ReconnectDecision.GiveUp(error)
        if (error is VpnError.RateLimited) return ReconnectDecision.RetryAfter(maxOf(error.retryAfterSeconds * 1000, backoffMs(attempt)))
        if (error is VpnError.SessionExpired) return ReconnectDecision.RetryAfter(500)   // a fresh session is cheap and needed
        return ReconnectDecision.RetryAfter(backoffMs(attempt))
    }
}

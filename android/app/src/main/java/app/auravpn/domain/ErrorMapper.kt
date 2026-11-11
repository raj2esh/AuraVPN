package app.auravpn.domain

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

object ErrorMapper {
    /** Maps a backend error response (HTTP status + machine code) to an honest user-facing error. */
    fun fromHttp(status: Int, code: String?, retryAfterSeconds: Long?): VpnError = when {
        status == 429 || code == "RATE_LIMITED" -> VpnError.RateLimited((retryAfterSeconds ?: 30).coerceIn(1, 600))
        code == "NO_CAPACITY" -> VpnError.NoServersAvailable
        code == "SERVER_UNAVAILABLE" -> VpnError.ServerUnavailable
        code == "PROVISIONING_FAILED" -> VpnError.ProvisioningFailed
        status == 401 -> VpnError.AuthFailed
        status == 410 || code == "SESSION_GONE" -> VpnError.SessionExpired
        status == 400 -> VpnError.ConfigInvalid
        status in 500..599 -> VpnError.BackendUnreachable
        else -> VpnError.BackendUnreachable
    }

    fun fromThrowable(t: Throwable): VpnError = when (t) {
        is SSLException -> VpnError.InsecureConnection            // never fall back to plaintext or ignore the failure
        is kotlinx.serialization.SerializationException, is IllegalArgumentException -> VpnError.MalformedResponse
        // A refused/timed-out/unresolvable request only proves the SERVICE could not be reached: Wi-Fi may be perfectly fine
        // (service stopped, wrong URL, blocked port). "No internet" is decided from the device's own network state, never from this.
        is UnknownHostException, is SocketTimeoutException, is IOException -> VpnError.BackendUnreachable
        else -> VpnError.BackendUnreachable
    }
}

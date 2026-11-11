package app.auravpn.data.api

import app.auravpn.BuildConfig
import app.auravpn.domain.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CertificatePinner
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.*
import java.util.concurrent.TimeUnit

// ---- wire contract (mirrors backend/shared; documented in docs/API.md)
@Serializable data class ServerDto(
    val id: String, val name: String, val countryCode: String, val country: String, val city: String, val status: String,
    val loadPercent: Int, val available: Boolean, val supportsIpv6: Boolean, val endpointHost: String, val probeUrl: String? = null,
)
@Serializable data class ServerListDto(val servers: List<ServerDto>, val generatedAt: Long)
@Serializable data class AllocateRequestDto(val publicKey: String, val serverId: String? = null)
@Serializable data class TunnelDto(
    val serverPublicKey: String, val endpointHost: String, val endpointPort: Int, val addressV4: String, val addressV6: String? = null,
    val dns: List<String>, val mtu: Int, val allowedIps: List<String> = emptyList(), val persistentKeepalive: Int = 25, val verifyUrl: String? = null,
)
@Serializable data class AllocateResponseDto(val sessionId: String, val sessionToken: String, val expiresAt: Long, val renewAfter: Long, val server: ServerDto, val tunnel: TunnelDto)
@Serializable data class RenewDto(val sessionId: String, val expiresAt: Long, val renewAfter: Long)
@Serializable data class IpDto(val ip: String)
@Serializable data class ErrorDto(val error: String = "", val message: String = "")

interface AuraApi {
    @GET("api/v1/servers") suspend fun servers(): ServerListDto
    @GET("api/v1/whoami") suspend fun whoami(): IpDto
    @POST("api/v1/session/allocate") suspend fun allocate(@Body body: AllocateRequestDto): AllocateResponseDto
    @POST("api/v1/session/{id}/renew") suspend fun renew(@Path("id") id: String, @Header("Authorization") bearer: String): RenewDto
    @DELETE("api/v1/session/{id}") suspend fun release(@Path("id") id: String, @Header("Authorization") bearer: String)
}

fun ServerDto.toDomain() = Server(id, name, countryCode, country, city, status, loadPercent.coerceIn(0, 100), available, supportsIpv6, endpointHost, probeUrl)
fun TunnelDto.toDomain() = TunnelParams(serverPublicKey, endpointHost, endpointPort, addressV4, addressV6, dns, mtu, persistentKeepalive, verifyUrl)

object ApiFactory {
    val json = Json { ignoreUnknownKeys = true }

    /** HTTPS only in release builds. Timeouts are short and no request/response logging exists anywhere. */
    fun client(pins: List<String> = BuildConfig.API_PINS.split(',').map { it.trim() }.filter { it.isNotEmpty() }, host: String? = null, base: OkHttpClient.Builder = OkHttpClient.Builder()): OkHttpClient {
        val b = base.connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS)
        if (pins.isNotEmpty() && host != null) b.certificatePinner(CertificatePinner.Builder().apply { pins.forEach { add(host, it) } }.build())
        return b.build()
    }

    fun create(baseUrl: String, http: OkHttpClient): AuraApi {
        require(baseUrl.startsWith("https://") || (BuildConfig.DEBUG && baseUrl.startsWith("http://"))) { "API base URL must be https" }
        return Retrofit.Builder().baseUrl(baseUrl).client(http).addConverterFactory(json.asConverterFactory("application/json".toMediaType())).build().create(AuraApi::class.java)
    }
}

/** Calls the control plane and converts every failure into an honest [VpnError]. Secrets never reach logs. */
class BackendClient(private val api: AuraApi) {
    private suspend fun <T> call(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: kotlinx.coroutines.CancellationException) { throw e
    } catch (e: HttpException) {
        val err = runCatching { e.response()?.errorBody()?.string()?.let { ApiFactory.json.decodeFromString<ErrorDto>(it) } }.getOrNull()
        Result.failure(VpnException(ErrorMapper.fromHttp(e.code(), err?.error, e.response()?.headers()?.get("Retry-After")?.toLongOrNull())))
    } catch (e: Throwable) {
        Result.failure(VpnException(ErrorMapper.fromThrowable(e)))
    }

    suspend fun servers() = call { api.servers() }.map { l -> l.servers.map { it.toDomain() } }
    suspend fun whoami() = call { api.whoami().ip }
    suspend fun allocate(publicKey: String, serverId: String?) = call { api.allocate(AllocateRequestDto(publicKey, serverId)) }
    suspend fun renew(id: String, token: String) = call { api.renew(id, "Bearer $token") }
    suspend fun release(id: String, token: String) = call { api.release(id, "Bearer $token") }
}

class VpnException(val error: VpnError) : Exception(error.title)

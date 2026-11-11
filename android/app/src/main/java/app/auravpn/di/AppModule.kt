package app.auravpn.di

import android.content.Context
import app.auravpn.BuildConfig
import app.auravpn.data.api.ApiFactory
import app.auravpn.data.api.BackendClient
import app.auravpn.data.local.HistoryRepository
import app.auravpn.data.local.SettingsRepository
import app.auravpn.data.security.SessionVault
import app.auravpn.domain.SessionRecord
import app.auravpn.vpn.*
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides @Singleton fun scope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Provides @Singleton fun settings(@ApplicationContext c: Context) = SettingsRepository(c)
    @Provides @Singleton fun history(@ApplicationContext c: Context) = HistoryRepository(c)
    @Provides @Singleton fun vault(@ApplicationContext c: Context) = SessionVault(c)

    @Provides @Singleton fun http(): OkHttpClient = ApiFactory.client(host = BuildConfig.API_BASE_URL.toHttpUrlOrNull()?.host)
    @Provides @Singleton fun backend(http: OkHttpClient): BackendClient = BackendClient(ApiFactory.create(BuildConfig.API_BASE_URL, http))
    @Provides @Singleton fun gateway(b: BackendClient, v: SessionVault): SessionGateway = when {
        !BuildConfig.API_BASE_URL.contains("api.invalid") -> BackendSessionGateway(b, v)
        BuildConfig.DEV_MODE_AVAILABLE -> DevTestGateway()   // debug builds only; see DevGateways.kt
        else -> UnconfiguredGateway
    }
    @Provides @Singleton fun tunnel(@ApplicationContext c: Context): TunnelBackend = GoTunnelBackend(c)
    @Provides @Singleton fun network(@ApplicationContext c: Context): NetworkState = AndroidNetworkMonitor(c)
    @Provides @Singleton fun prober(http: OkHttpClient) = LatencyProber(http)

    @Provides @Singleton fun manager(
        @ApplicationContext c: Context, scope: CoroutineScope, tunnel: TunnelBackend, gateway: SessionGateway, network: NetworkState,
        settings: SettingsRepository, history: HistoryRepository,
    ): VpnManager = VpnManager(
        scope, tunnel, gateway, AndroidPermissionGate(c), network, OkHttpVerifier(BuildConfig.API_BASE_URL),
        object : HistoryRecorder { override suspend fun add(r: SessionRecord) = history.add(r) },
        { settings.flow.first() }, { settings.recordUse(it) },
    )
}

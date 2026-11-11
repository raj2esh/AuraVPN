package app.auravpn.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.auravpn.data.local.AppSettings
import app.auravpn.data.local.HistoryRepository
import app.auravpn.data.local.SettingsRepository
import app.auravpn.domain.*
import app.auravpn.vpn.*
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ServerLoad {
    data object Loading : ServerLoad
    data class Ready(val servers: List<Server>) : ServerLoad
    data class Failed(val error: VpnError) : ServerLoad
}

/** The one source of truth for the location list: only what the backend returned, with real measured latency. */
@Singleton
class ServerRepository @Inject constructor(private val gateway: SessionGateway, private val prober: LatencyProber, private val network: NetworkState) {
    private val _state = MutableStateFlow<ServerLoad>(ServerLoad.Loading)
    val state: StateFlow<ServerLoad> = _state.asStateFlow()
    private val _latency = MutableStateFlow<Map<String, Int?>>(emptyMap())
    val latency: StateFlow<Map<String, Int?>> = _latency.asStateFlow()

    suspend fun refresh(measureLatency: Boolean) {
        if (_state.value !is ServerLoad.Ready) _state.value = ServerLoad.Loading
        gateway.servers().fold(
            onSuccess = { _state.value = ServerLoad.Ready(it); if (measureLatency) _latency.value = prober.measure(it) },
            onFailure = {
                if (_state.value !is ServerLoad.Ready) {
                    val e = (it as? app.auravpn.data.api.VpnException)?.error ?: VpnError.BackendUnreachable
                    // Only blame the device's connection when Android itself reports no usable network.
                    _state.value = ServerLoad.Failed(if (!network.available.value && e is VpnError.BackendUnreachable) VpnError.NetworkUnavailable else e)
                }
            },
        )
    }
}

@HiltViewModel
class MainViewModel @Inject constructor(private val settings: SettingsRepository) : ViewModel() {
    val state: StateFlow<AppSettings?> = settings.flow.map<AppSettings, AppSettings?> { it }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    fun finishOnboarding() { viewModelScope.launch { settings.setOnboarded() } }
}

@HiltViewModel
class HomeViewModel @Inject constructor(
    @ApplicationContext private val context: Context, val manager: VpnManager, private val settings: SettingsRepository, private val servers: ServerRepository,
) : ViewModel() {
    val state = manager.state; val live = manager.live; val session = manager.session; val ip = manager.ip
    val settingsFlow: StateFlow<AppSettings> = settings.flow.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val ranked: StateFlow<List<RankedServer>> = combine(servers.state, servers.latency, settings.flow) { l, lat, s ->
        (l as? ServerLoad.Ready)?.let { ServerRanking.rank(it.servers, lat, s.favorites, s.recents) } ?: emptyList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val serversState = servers.state

    /** The server a tap on Connect will use: the user's choice if still available, otherwise the best available one. */
    val target: StateFlow<RankedServer?> = combine(ranked, settings.flow) { r, s ->
        r.firstOrNull { it.server.id == s.selectedServerId && it.server.available } ?: ServerRanking.recommended(r)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val automatic: StateFlow<Boolean> = settings.flow.map { it.selectedServerId == null }.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    init { refresh() }
    fun refresh() { viewModelScope.launch { servers.refresh(measureLatency = manager.state.value is ConnectionState.Disconnected || manager.state.value is ConnectionState.Error) } }

    fun toggle() {
        when (manager.state.value) {
            is ConnectionState.Disconnected, is ConnectionState.Error -> {
                ConnectionService.start(context)
                manager.connect(target.value?.server?.id, fallbackToAnyServer = automatic.value)
            }
            else -> manager.disconnect()
        }
    }
    fun onPermissionResult(granted: Boolean) = manager.onPermissionResult(granted)
}

@HiltViewModel
class LocationsViewModel @Inject constructor(private val servers: ServerRepository, private val settings: SettingsRepository, val manager: VpnManager) : ViewModel() {
    val query = MutableStateFlow("")
    val load = servers.state
    val ranked: StateFlow<List<RankedServer>> = combine(servers.state, servers.latency, settings.flow) { l, lat, s ->
        (l as? ServerLoad.Ready)?.let { ServerRanking.rank(it.servers, lat, s.favorites, s.recents) } ?: emptyList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val selectedId: StateFlow<String?> = settings.flow.map { it.selectedServerId }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val connectedServerId: StateFlow<String?> = combine(manager.state, manager.session) { st, s -> if (st is ConnectionState.Connected) s?.server?.id else null }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    var refreshing = MutableStateFlow(false)

    init { refresh() }
    fun refresh() { viewModelScope.launch { refreshing.value = true; servers.refresh(manager.state.value is ConnectionState.Disconnected || manager.state.value is ConnectionState.Error); refreshing.value = false } }
    fun select(id: String?) { viewModelScope.launch { settings.selectServer(id) } }
    fun toggleFavorite(id: String) { viewModelScope.launch { settings.toggleFavorite(id) } }
}

@HiltViewModel
class StatsViewModel @Inject constructor(history: HistoryRepository, val manager: VpnManager) : ViewModel() {
    val records: StateFlow<List<SessionRecord>> = history.flow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val state = manager.state; val live = manager.live; val session = manager.session
}

@HiltViewModel
class SettingsViewModel @Inject constructor(private val settings: SettingsRepository, private val history: HistoryRepository, val manager: VpnManager) : ViewModel() {
    val state: StateFlow<AppSettings> = settings.flow.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val connection = manager.state; val session = manager.session
    fun autoConnect(v: Boolean) { viewModelScope.launch { settings.setAutoConnectOnLaunch(v) } }
    fun autoReconnect(v: Boolean) { viewModelScope.launch { settings.setAutoReconnect(v) } }
    fun historyEnabled(v: Boolean) { viewModelScope.launch { settings.setHistoryEnabled(v) } }
    fun clearHistory() { viewModelScope.launch { history.clear(); settings.clearUsage() } }
    fun disconnect() = manager.disconnect()
}

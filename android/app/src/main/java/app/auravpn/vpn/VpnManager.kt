package app.auravpn.vpn

import app.auravpn.data.local.AppSettings
import app.auravpn.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/**
 * Owns the whole connection lifecycle. The UI only ever reads [state]; "Connected" is produced solely by
 * [ConnectionStateMachine] after: tunnel up -> WireGuard handshake observed -> traffic verified through the tunnel.
 */
class VpnManager(
    private val scope: CoroutineScope,
    private val tunnel: TunnelBackend,
    private val gateway: SessionGateway,
    private val gate: PermissionGate,
    private val network: NetworkState,
    private val verifier: ConnectivityVerifier,
    private val history: HistoryRecorder,
    private val settings: suspend () -> AppSettings,
    private val onUsed: suspend (serverId: String) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val policy: ReconnectPolicy = ReconnectPolicy(),
    private val handshakeTimeoutMs: Long = 15_000,
    private val pollMs: Long = 500,
    private val staleHandshakeMs: Long = 200_000,
    private val probeIntervalMs: Long = 45_000,
    private val probeFailuresToDrop: Int = 2,
    /** Poll period while nothing is observing live stats (app in background): fewer wake-ups, same safety checks. */
    private val idleTickMs: Long = 5_000,
) {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()
    private val _live = MutableStateFlow(LiveStats())
    val live: StateFlow<LiveStats> = _live.asStateFlow()
    private val _session = MutableStateFlow<SessionInfo?>(null)
    val session: StateFlow<SessionInfo?> = _session.asStateFlow()
    private val _ip = MutableStateFlow<IpCheck>(IpCheck.Unknown)
    val ip: StateFlow<IpCheck> = _ip.asStateFlow()
    private val _permission = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** The UI collects this and shows Android's VPN consent dialog, then calls [onPermissionResult]. */
    val permissionRequests: SharedFlow<Unit> = _permission.asSharedFlow()

    private var permissionResult: CompletableDeferred<Boolean>? = null
    private var job: Job? = null
    private var networkJob: Job? = null
    @Volatile private var wantConnection = false
    private val interrupts = Channel<Interrupt>(Channel.CONFLATED)
    private val meter = TrafficMeter()
    private var current: Allocated? = null
    private var connectedAtMs = 0L

    private sealed interface Interrupt { data object Lost : Interrupt; data object Changed : Interrupt }
    /** Deliberately NOT a CancellationException: a failing child must cancel the enclosing attempt scope. */
    private class InterruptSignal(val why: Interrupt) : Exception("interrupted")
    private sealed interface Ended {
        data class WithError(val error: VpnError, val connectedBefore: Boolean) : Ended
        data class ByInterrupt(val why: Interrupt) : Ended
    }

    private fun dispatch(e: ConnEvent) { _state.update { ConnectionStateMachine.reduce(it, e) } }

    // ------------------------------------------------------------------ public API
    /**
     * @param fallbackToAnyServer true for "Automatic": if the chosen server becomes unavailable, let the backend pick another
     *        one instead of failing. An explicit user choice (false) is never swapped for another location.
     */
    fun connect(serverId: String?, fallbackToAnyServer: Boolean = false) {
        if (_state.value !is ConnectionState.Disconnected && _state.value !is ConnectionState.Error) return
        wantConnection = true
        _ip.value = IpCheck.Unknown
        dispatch(ConnEvent.UserConnect)
        job = scope.launch { connectionLoop(serverId, fallbackToAnyServer) }
        networkJob = scope.launch {
            network.events.collect { e ->
                when (e) {
                    NetworkEvent.Lost -> interrupts.trySend(Interrupt.Lost)
                    NetworkEvent.Changed -> interrupts.trySend(Interrupt.Changed)
                    NetworkEvent.Available -> {}
                }
            }
        }
    }

    fun onPermissionResult(granted: Boolean) { permissionResult?.complete(granted) }

    fun disconnect() {
        wantConnection = false
        val s = _state.value
        if (s is ConnectionState.Disconnected) return
        dispatch(ConnEvent.UserDisconnect)
        permissionResult?.complete(false)
        val old = job
        job = scope.launch {
            old?.cancelAndJoin()
            withContext(NonCancellable) { endSession("user", releaseServer = true) }
        }
    }

    /** After a process restart: if a live session was stored, release it on the server and clear local secrets. */
    suspend fun recoverStaleSession() {
        val stale = gateway.restore() ?: return
        if (_state.value !is ConnectionState.Disconnected) return
        runCatching { tunnel.down() }
        gateway.release(stale); gateway.forget()
    }

    // ------------------------------------------------------------------ orchestration
    private suspend fun connectionLoop(initialServerId: String?, fallbackToAnyServer: Boolean) {
        var serverId = initialServerId
        try {
            if (gate.needsPermission()) {
                dispatch(ConnEvent.PermissionRequired)
                val d = CompletableDeferred<Boolean>().also { permissionResult = it }
                _permission.emit(Unit)
                if (!d.await()) { dispatch(ConnEvent.PermissionDenied); wantConnection = false; networkJob?.cancel(); return }
                dispatch(ConnEvent.PermissionGranted)
            }
            var attempt = 0
            var reuse: Allocated? = null
            while (wantConnection) {
                val ended = try { runAttempt(serverId, reuse) } catch (i: InterruptSignal) { Ended.ByInterrupt(i.why) }
                when (ended) {
                    is Ended.ByInterrupt -> {
                        reuse = current   // same session, new socket
                        stopTunnelOnly()
                        if (ended.why == Interrupt.Lost || !network.available.value) {
                            dispatch(ConnEvent.NetworkLost()); network.available.first { it }
                        } else dispatch(ConnEvent.NetworkChanged())
                        interrupts.tryReceive()
                    }
                    is Ended.WithError -> {
                        stopTunnelOnly()
                        if (ended.error is VpnError.ServerUnavailable && fallbackToAnyServer && serverId != null) {
                            serverId = null            // Automatic: any available server will do
                            current?.let { old -> withContext(NonCancellable) { runCatching { gateway.release(old) } } }
                            gateway.forget(); current = null; reuse = null
                            dispatch(ConnEvent.Failure(ended.error, willRetry = true, attempt = attempt + 1)); delay(500); continue
                        }
                        if (ended.connectedBefore) attempt = 0
                        attempt++
                        val s = settings()
                        when (val d = policy.decide(ended.error, attempt, wantConnection, s.autoReconnect, network.available.value)) {
                            is ReconnectDecision.RetryAfter -> {
                                dispatch(ConnEvent.Failure(ended.error, willRetry = true, attempt = attempt))
                                // Retry with a FRESH session: the node may have restarted and forgotten our peer, so reusing the old
                                // one could never succeed. Only network interruptions (above) keep the same session.
                                current?.let { old -> withContext(NonCancellable) { runCatching { gateway.release(old) } } }
                                gateway.forget(); current = null; reuse = null
                                delay(d.delayMs)
                            }
                            ReconnectDecision.WaitForNetwork -> {
                                dispatch(ConnEvent.Failure(ended.error, willRetry = true, attempt = attempt)); reuse = current
                                network.available.first { it }
                            }
                            is ReconnectDecision.GiveUp -> {
                                wantConnection = false
                                dispatch(ConnEvent.GaveUp(d.error))   // Error first: the later TunnelDown must not overwrite it
                                withContext(NonCancellable) { endSession(d.error.title, releaseServer = true) }
                                return
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
    }

    /** One full connect + monitor cycle; returns only when the tunnel ends for some reason. */
    private suspend fun runAttempt(serverId: String?, reuse: Allocated?): Ended = coroutineScope {
        val watcher = launch { throw InterruptSignal(interrupts.receive()) }
        try { doAttempt(serverId, reuse) } finally { watcher.cancel() }
    }

    private suspend fun doAttempt(serverId: String?, reuse: Allocated?): Ended {
        if (!network.available.value) return Ended.WithError(VpnError.NetworkUnavailable, false)
        if (_state.value is ConnectionState.Reconnecting || _state.value is ConnectionState.Preparing) { /* keep */ }
        val before = if (_ip.value is IpCheck.Verified) (_ip.value as IpCheck.Verified).before else gateway.whoami().getOrNull()
        val alloc = reuse ?: gateway.allocate(serverId).getOrElse { return Ended.WithError((it as? app.auravpn.data.api.VpnException)?.error ?: VpnError.BackendUnreachable, false) }
        current = alloc; _session.value = alloc.session
        val config = ConfigBuilder.build(alloc.privateKey, alloc.session.tunnel).getOrElse { return Ended.WithError(VpnError.ConfigInvalid, false) }
        dispatch(ConnEvent.SessionReady)
        meter.reset(); _live.value = LiveStats()
        val started = clock()
        try { tunnel.up(config) } catch (e: TunnelException) { return Ended.WithError(e.error, false) }
        dispatch(ConnEvent.TunnelUp)

        // A handshake is the first real proof the server accepted our key. Without it we are NOT protected.
        val handshakeDeadline = clock() + handshakeTimeoutMs
        while (true) {
            val st = tunnel.stats()
            if (st != null && st.latestHandshakeMs > 0 && st.latestHandshakeMs >= started - 1_000) break
            if (clock() >= handshakeDeadline) return Ended.WithError(VpnError.HandshakeTimeout, false)
            delay(pollMs)
        }
        dispatch(ConnEvent.HandshakeConfirmed)

        val v = verifier.verify(alloc.session.tunnel.verifyUrl)
        if (v.isFailure) return Ended.WithError(VpnError.NoRouteThroughTunnel, false)
        connectedAtMs = clock()
        dispatch(ConnEvent.Verified(connectedAtMs))
        if (_state.value !is ConnectionState.Connected) return Ended.WithError(VpnError.TunnelStartFailed("Unexpected state"), false)
        _ip.value = IpCheck.Verified(before, v.getOrNull())
        onUsed(alloc.session.server.id)
        return monitor(alloc)
    }

    private suspend fun monitor(initial: Allocated): Ended {
        var a = initial
        var nextRenewAt = clock() + a.session.renewInMs()
        var staleSince = 0L
        var nextProbeAt = clock() + probeIntervalMs
        var probeFailures = 0
        while (true) {
            delay(if (_live.subscriptionCount.value > 0) 1_000 else idleTickMs)   // 1 s only while a screen shows live numbers
            val now = clock()
            // Liveness probe THROUGH the tunnel: a handshake can look fresh for minutes after the server died.
            if (now >= nextProbeAt) {
                nextProbeAt = now + probeIntervalMs
                if (verifier.verify(a.session.tunnel.verifyUrl).isSuccess) probeFailures = 0 else if (++probeFailures >= probeFailuresToDrop) return Ended.WithError(VpnError.NoRouteThroughTunnel, true)
            }
            tunnel.stats()?.let { s ->
                _live.value = LiveStats(s.rx, s.tx, meter.update(s.rx, s.tx, now) ?: _live.value.speed, s.latestHandshakeMs)
                if (s.latestHandshakeMs > 0 && now - s.latestHandshakeMs > staleHandshakeMs) { if (staleSince == 0L) staleSince = now else if (now - staleSince > 30_000) return Ended.WithError(VpnError.NoRouteThroughTunnel, true) } else staleSince = 0
            } ?: return Ended.WithError(VpnError.TunnelStartFailed("The tunnel stopped unexpectedly"), true)
            if (now >= nextRenewAt) {
                gateway.renew(a).fold(
                    onSuccess = { a = it; current = it; _session.value = it.session; nextRenewAt = now + it.session.renewInMs() },
                    onFailure = { e ->
                        val err = (e as? app.auravpn.data.api.VpnException)?.error
                        if (err is VpnError.SessionExpired || err is VpnError.AuthFailed) return Ended.WithError(VpnError.SessionExpired, true)
                        nextRenewAt = now + 30_000 // backend briefly unreachable: keep the tunnel, try again soon
                    },
                )
            }
        }
    }

    private suspend fun stopTunnelOnly() { withContext(NonCancellable) { runCatching { tunnel.down() } } }

    /** Ends the session for good: tunnel down, server told, secrets wiped, history written. */
    private suspend fun endSession(reason: String, releaseServer: Boolean) {
        val a = current
        val live = _live.value
        runCatching { tunnel.down() }
        if (releaseServer && a != null) runCatching { gateway.release(a) }
        gateway.forget()
        if (a != null && connectedAtMs > 0 && settings().historyEnabled) {
            val dur = ((clock() - connectedAtMs) / 1000).coerceAtLeast(0)
            runCatching { history.add(SessionRecord(a.session.sessionId, "${a.session.server.city}, ${a.session.server.country}", connectedAtMs, dur, live.rx, live.tx, reason)) }
        }
        current = null; connectedAtMs = 0; _session.value = null; _live.value = LiveStats(); meter.reset()
        networkJob?.cancel(); interrupts.tryReceive()
        dispatch(ConnEvent.TunnelDown)
    }
}

/** Seconds -> ms until the session should be renewed, derived only from server-supplied numbers (device clock independent). */
fun SessionInfo.renewInMs(): Long = (((expiresAtEpochSec - renewAfterEpochSec) / 2).coerceIn(10, 3600)) * 1000

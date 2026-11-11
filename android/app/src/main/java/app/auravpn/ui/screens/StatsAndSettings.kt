package app.auravpn.ui.screens

import android.content.Intent
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import app.auravpn.BuildConfig
import app.auravpn.domain.*
import app.auravpn.ui.SettingsViewModel
import app.auravpn.ui.StatsViewModel
import app.auravpn.ui.components.*
import app.auravpn.ui.theme.Aura
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

@Composable
fun StatsScreen(vm: StatsViewModel = hiltViewModel()) {
    val records by vm.records.collectAsStateWithLifecycle(); val state by vm.state.collectAsStateWithLifecycle(); val live by vm.live.collectAsStateWithLifecycle(); val session by vm.session.collectAsStateWithLifecycle()
    val now = rememberTickingNow(state is ConnectionState.Connected)
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("Statistics", style = MaterialTheme.typography.displaySmall) }
        item {
            GlassCard(Modifier.fillMaxWidth()) {
                Muted("Current session", style = MaterialTheme.typography.labelMedium); Spacer(Modifier.height(6.dp))
                val c = state as? ConnectionState.Connected
                if (c == null) Text("Not connected", style = MaterialTheme.typography.titleMedium)
                else {
                    InfoRow("Server", session?.server?.let { "${it.city}, ${it.country}" } ?: "—")
                    InfoRow("Duration", Format.duration(((now - c.sinceEpochMs) / 1000).coerceAtLeast(0)))
                    InfoRow("Downloaded", Format.bytes(live.rx)); InfoRow("Uploaded", Format.bytes(live.tx))
                }
            }
        }
        item {
            GlassCard(Modifier.fillMaxWidth()) {
                Muted("All recorded sessions", style = MaterialTheme.typography.labelMedium); Spacer(Modifier.height(6.dp))
                InfoRow("Sessions", records.size.toString()); InfoRow("Total time", Format.duration(records.sumOf { it.durationSec }))
                InfoRow("Downloaded", Format.bytes(records.sumOf { it.rxBytes })); InfoRow("Uploaded", Format.bytes(records.sumOf { it.txBytes }))
                Muted("Counts only: AuraVPN never records which sites you visit.", Modifier.padding(top = 6.dp), MaterialTheme.typography.labelMedium)
            }
        }
        item { Text("Recent connections", style = MaterialTheme.typography.titleLarge) }
        if (records.isEmpty()) item { EmptyBlock("No sessions yet", "Connections you make will appear here, stored only on this phone.") }
        items(records.take(30), key = { it.id + it.startedAtEpochMs }) { r ->
            GlassCard(Modifier.fillMaxWidth()) {
                Text(r.serverLabel, style = MaterialTheme.typography.titleMedium)
                Muted(fmt.format(Date(r.startedAtEpochMs)) + " · " + Format.duration(r.durationSec), style = MaterialTheme.typography.labelMedium)
                Muted("↓ ${Format.bytes(r.rxBytes)}   ↑ ${Format.bytes(r.txBytes)}", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
fun SettingsScreen(onDetails: () -> Unit, onPrivacy: () -> Unit, onTerms: () -> Unit, vm: SettingsViewModel = hiltViewModel()) {
    val s by vm.state.collectAsStateWithLifecycle(); val conn by vm.connection.collectAsStateWithLifecycle(); val session by vm.session.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmClear by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Settings", style = MaterialTheme.typography.displaySmall)

        Muted("Connection", style = MaterialTheme.typography.labelMedium)
        ToggleRow("Connect when the app opens", "Starts the VPN on launch if you've already granted Android's VPN permission.", s.autoConnectOnLaunch, vm::autoConnect)
        ToggleRow("Reconnect automatically", "Retries with increasing delays after a drop, and waits for the network instead of polling.", s.autoReconnect, vm::autoReconnect)

        GlassCard(Modifier.fillMaxWidth()) {
            Text("Kill switch", style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(4.dp))
            Muted("Only Android itself can guarantee that nothing leaves your phone when the VPN drops. In Android's VPN settings, open AuraVPN and turn on “Always-on VPN” and “Block connections without VPN”. AuraVPN can't enable this for you, and the in-app reconnect setting above is not a substitute.", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp)); SoftButton("Open Android VPN settings", { context.startActivity(Intent(AndroidSettings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) })
        }

        GlassCard(Modifier.fillMaxWidth(), onClick = onDetails) {
            Text("Connection details", style = MaterialTheme.typography.titleMedium); Muted("Protocol, DNS and tunnel information", style = MaterialTheme.typography.labelMedium)
        }
        GlassCard(Modifier.fillMaxWidth()) {
            Text("DNS", style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(4.dp))
            Muted(if (session != null) "Using ${session!!.tunnel.dns.joinToString()} through the tunnel." else "While connected, all DNS lookups go through the tunnel to the resolver the server assigns. You can't pick a different one in this version.", style = MaterialTheme.typography.bodyMedium)
        }
        GlassCard(Modifier.fillMaxWidth()) {
            Text("Protocol", style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(4.dp))
            Muted("WireGuard®, using the official wireguard-android tunnel library. All IPv4 and IPv6 traffic is routed into the tunnel.", style = MaterialTheme.typography.bodyMedium)
        }

        Muted("Privacy", style = MaterialTheme.typography.labelMedium)
        ToggleRow("Keep session history", "A local list of past sessions (time, place, bytes). Never uploaded.", s.historyEnabled, vm::historyEnabled)
        SoftButton("Clear local history & usage", { confirmClear = true }, Modifier.fillMaxWidth())
        SoftButton("Privacy policy", onPrivacy, Modifier.fillMaxWidth()); SoftButton("Terms of service", onTerms, Modifier.fillMaxWidth())

        Muted("About", style = MaterialTheme.typography.labelMedium)
        GlassCard(Modifier.fillMaxWidth()) {
            InfoRow("Version", BuildConfig.VERSION_NAME); InfoRow("Support", "Not configured in this build")
        }
        if (conn !is ConnectionState.Disconnected && conn !is ConnectionState.Error) PrimaryButton("Disconnect VPN", vm::disconnect, Modifier.fillMaxWidth())
        Spacer(Modifier.height(24.dp))
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false }, title = { Text("Clear local history?") },
        text = { Text("This deletes the session list, favourites' usage markers and the remembered location from this phone. It can't be undone.") },
        confirmButton = { TextButton({ vm.clearHistory(); confirmClear = false }) { Text("Clear") } }, dismissButton = { TextButton({ confirmClear = false }) { Text("Cancel") } })
}

@Composable
private fun ToggleRow(title: String, hint: String, value: Boolean, onChange: (Boolean) -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleMedium); Muted(hint, style = MaterialTheme.typography.labelMedium) }
            Switch(value, onChange)
        }
    }
}

@Composable
fun TextScreen(title: String, body: String, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) { IconButton(onBack) { Icon(Icons.Default.ArrowBack, "Back") }; Text(title, style = MaterialTheme.typography.titleLarge) }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) { Text(body, style = MaterialTheme.typography.bodyLarge) }
    }
}

@Composable
fun DetailsScreen(onBack: () -> Unit, vm: SettingsViewModel = hiltViewModel(), stats: StatsViewModel = hiltViewModel()) {
    val conn by vm.connection.collectAsStateWithLifecycle(); val session by vm.session.collectAsStateWithLifecycle(); val live by stats.live.collectAsStateWithLifecycle()
    val now = rememberTickingNow(conn is ConnectionState.Connected)
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) { IconButton(onBack) { Icon(Icons.Default.ArrowBack, "Back") }; Text("Connection details", style = MaterialTheme.typography.titleLarge) }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassCard(Modifier.fillMaxWidth()) {
                InfoRow("State", stateLabel(conn))
                InfoRow("Location", session?.server?.let { "${it.city}, ${it.country}" } ?: "—")
                InfoRow("Protocol", "WireGuard")
                (conn as? ConnectionState.Connected)?.let { InfoRow("Duration", Format.duration(((now - it.sinceEpochMs) / 1000).coerceAtLeast(0))) }
                InfoRow("Data", if (conn is ConnectionState.Connected) "↓ ${Format.bytes(live.rx)}  ↑ ${Format.bytes(live.tx)}" else "—")
                InfoRow("Last handshake", if (live.lastHandshakeMs > 0) "${((now - live.lastHandshakeMs) / 1000).coerceAtLeast(0)} s ago" else "—")
            }
            session?.let { se ->
                GlassCard(Modifier.fillMaxWidth()) {
                    InfoRow("DNS", se.tunnel.dns.joinToString()); InfoRow("Tunnel address", se.tunnel.addressV4); InfoRow("MTU", se.tunnel.mtu.toString())
                    InfoRow("IPv6", if (se.server.supportsIpv6) "Tunnelled" else "Blocked (this server has no IPv6, so IPv6 traffic is dropped, not leaked)")
                    Muted("Keys and session tokens are never shown.", Modifier.padding(top = 6.dp), MaterialTheme.typography.labelMedium)
                }
            }
            (conn as? ConnectionState.Error)?.let { ErrorCard(it.error.title, it.error.detail) }
        }
    }
}

package app.auravpn.ui.screens

import android.app.Activity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import app.auravpn.vpn.IpCheck
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import app.auravpn.domain.*
import app.auravpn.ui.HomeViewModel
import app.auravpn.ui.ServerLoad
import app.auravpn.ui.components.*
import app.auravpn.ui.theme.Aura
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(onSettings: () -> Unit, onLocations: () -> Unit, onDetails: () -> Unit, vm: HomeViewModel = hiltViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle(); val live by vm.live.collectAsStateWithLifecycle(); val session by vm.session.collectAsStateWithLifecycle(); val ip by vm.ip.collectAsStateWithLifecycle()
    val target by vm.target.collectAsStateWithLifecycle(); val automatic by vm.automatic.collectAsStateWithLifecycle(); val loadState by vm.serversState.collectAsStateWithLifecycle(); val settings by vm.settingsFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { vm.onPermissionResult(it.resultCode == Activity.RESULT_OK) }
    LaunchedEffect(Unit) { vm.manager.permissionRequests.collect { VpnService.prepare(context)?.let { i -> consent.launch(i) } ?: vm.onPermissionResult(true) } }
    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.toggle() }
    fun onTap() {
        val needsNotif = Build.VERSION.SDK_INT >= 33 && state is ConnectionState.Disconnected &&
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        if (needsNotif) notif.launch(android.Manifest.permission.POST_NOTIFICATIONS) else vm.toggle()   // connecting works even if the notification is declined
    }

    // optional auto-connect, once per app launch and only when Android's VPN consent is already granted
    var autoTried by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(settings.autoConnectOnLaunch, target) {
        if (!autoTried && settings.autoConnectOnLaunch && state is ConnectionState.Disconnected && target != null && VpnService.prepare(context) == null) { autoTried = true; vm.toggle() }
    }

    val now = rememberTickingNow(state is ConnectionState.Connected)

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("AuraVPN", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                val protectedNow = ConnectionStateMachine.isProtected(state)
                Box(Modifier.size(10.dp).clip(CircleShape).background(if (protectedNow) Aura.cyan else Aura.danger.copy(alpha = 0.8f)))
                Spacer(Modifier.width(6.dp)); Text(if (protectedNow) "Protected" else "Not protected", style = MaterialTheme.typography.labelMedium, color = if (protectedNow) Aura.cyan else Aura.muted)
                IconButton(onSettings) { Icon(Icons.Default.Settings, "Settings") }
            }
        }
        item {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(8.dp))
                ConnectButton(state, ::onTap)
                Spacer(Modifier.height(12.dp))
                Text(stateLabel(state), style = MaterialTheme.typography.headlineSmall, color = if (state is ConnectionState.Connected) Aura.cyan else Aura.text, textAlign = TextAlign.Center)
                val sub = when (val s = state) {
                    ConnectionState.Disconnected -> if (target != null) "Tap to connect" else if (loadState is ServerLoad.Loading) "Looking for servers…" else "No server is available right now"
                    is ConnectionState.Connected -> Format.duration(((now - s.sinceEpochMs) / 1000).coerceAtLeast(0))
                    is ConnectionState.Reconnecting -> "${s.reason}. You are not protected."
                    is ConnectionState.Connecting -> "You are not protected yet"
                    else -> ""
                }
                if (sub.isNotEmpty()) Muted(sub, style = MaterialTheme.typography.bodyLarge)
            }
        }
        (state as? ConnectionState.Error)?.let { e -> item { ErrorCard(e.error.title, e.error.detail, action = { SoftButton("Try again", ::onTap) }) } }
        item {
            val shown = session?.server ?: target?.server
            GlassCard(Modifier.fillMaxWidth(), onClick = onLocations) {
                Muted(if (session != null) "Connected location" else if (automatic) "Location · automatic" else "Location", style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(6.dp))
                if (shown == null) Text(if (loadState is ServerLoad.Failed) "Couldn't load locations" else if (loadState is ServerLoad.Loading) "Loading…" else "No locations available", style = MaterialTheme.typography.titleMedium)
                else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(ServerRanking.flag(shown.countryCode), style = MaterialTheme.typography.headlineSmall)
                    Column(Modifier.weight(1f)) { Text("${shown.city}, ${shown.country}", style = MaterialTheme.typography.titleMedium); Muted("Free · ${shown.loadPercent}% busy", style = MaterialTheme.typography.labelMedium) }
                    target?.latencyMs?.takeIf { session == null }?.let { Pill("$it ms", Aura.cyan) }
                    Pill(if (shown.available || session != null) "Available" else "Unavailable", if (shown.available || session != null) Aura.ok else Aura.danger)
                }
                if (loadState is ServerLoad.Failed) { Spacer(Modifier.height(6.dp)); Muted((loadState as ServerLoad.Failed).error.detail, style = MaterialTheme.typography.labelMedium); TextButton({ vm.refresh() }) { Text("Retry") } }
            }
        }
        item {
            GlassCard(Modifier.fillMaxWidth(), onClick = onDetails) {
                Muted("Connection", style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(8.dp))
                val c = state is ConnectionState.Connected
                InfoRow("Public IP", if (!c) "Not protected" else when (val v = ip) { is IpCheck.Verified -> v.after ?: "Unavailable" else -> "Checking…" })
                (ip as? IpCheck.Verified)?.let { v -> if (c && v.after != null && v.before != null && !v.changed) Text("The address did not change. Traffic may not be leaving through the VPN server.", color = Aura.warn, style = MaterialTheme.typography.labelMedium) }
                InfoRow("Download", if (c) live.speed?.let { Format.rate(it.downBytesPerSec) } ?: "Measuring…" else "—")
                InfoRow("Upload", if (c) live.speed?.let { Format.rate(it.upBytesPerSec) } ?: "Measuring…" else "—")
                InfoRow("Data", if (c) "↓ ${Format.bytes(live.rx)}  ↑ ${Format.bytes(live.tx)}" else "—")
            }
        }
    }
}

@Composable
fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Muted(label, Modifier.weight(1f)); Text(value, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
    }
}

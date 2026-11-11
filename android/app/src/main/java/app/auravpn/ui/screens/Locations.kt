package app.auravpn.ui.screens

import androidx.compose.foundation.layout.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import app.auravpn.domain.*
import app.auravpn.ui.LocationsViewModel
import app.auravpn.ui.ServerLoad
import app.auravpn.ui.components.*
import app.auravpn.ui.theme.Aura

@Composable
fun LocationsScreen(onPicked: () -> Unit, vm: LocationsViewModel = hiltViewModel()) {
    val ranked by vm.ranked.collectAsStateWithLifecycle(); val load by vm.load.collectAsStateWithLifecycle(); val query by vm.query.collectAsStateWithLifecycle()
    val selected by vm.selectedId.collectAsStateWithLifecycle(); val connectedId by vm.connectedServerId.collectAsStateWithLifecycle(); val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val filtered = ServerRanking.search(ranked, query)
    val recommended = ServerRanking.recommended(ranked); val nearest = ServerRanking.nearest(ranked)

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 20.dp)) {
        Row(Modifier.padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Locations", style = MaterialTheme.typography.displaySmall, modifier = Modifier.weight(1f))
            IconButton({ vm.refresh() }, enabled = !refreshing) { Icon(Icons.Default.Refresh, "Refresh") }
        }
        OutlinedTextField(query, { vm.query.value = it }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true, leadingIcon = { Icon(Icons.Default.Search, null) }, placeholder = { Text("Search country or city") })
        if (connectedId != null) Muted("Changing the location takes effect the next time you connect.", Modifier.padding(top = 6.dp), MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(8.dp))
        when (val l = load) {
            ServerLoad.Loading -> LoadingBlock()
            is ServerLoad.Failed -> ErrorCard(l.error.title, l.error.detail, action = { SoftButton("Try again", { vm.refresh() }) })
            is ServerLoad.Ready -> if (l.servers.isEmpty()) EmptyBlock("No locations yet", "The AuraVPN service did not list any servers. They appear here as soon as they are available.")
            else LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                if (query.isBlank()) {
                    item {
                        val auto = selected == null
                        GlassCard(Modifier.fillMaxWidth(), onClick = { vm.select(null); onPicked() }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Automatic", style = MaterialTheme.typography.titleMedium)
                                    Muted(recommended?.let { "Best available now: ${ServerRanking.flag(it.server.countryCode)} ${it.server.city}" } ?: "No server is available right now", style = MaterialTheme.typography.labelMedium)
                                    nearest?.let { Muted("Nearest: ${it.server.city} (${it.latencyMs} ms)", style = MaterialTheme.typography.labelMedium) }
                                }
                                if (auto) Pill("Selected", Aura.cyan)
                            }
                        }
                    }
                }
                items(filtered, key = { it.server.id }) { r -> ServerRow(r, selected == r.server.id, connectedId == r.server.id, onPick = { vm.select(r.server.id); onPicked() }, onFav = { vm.toggleFavorite(r.server.id) }) }
                if (filtered.isEmpty()) item { EmptyBlock("Nothing matches", "Try a different country or city.") }
            }
        }
    }
}

@Composable
private fun ServerRow(r: RankedServer, selected: Boolean, connected: Boolean, onPick: () -> Unit, onFav: () -> Unit) {
    val s = r.server
    GlassCard(Modifier.fillMaxWidth(), onClick = if (s.available) onPick else null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(ServerRanking.flag(s.countryCode), style = MaterialTheme.typography.headlineSmall)
            Column(Modifier.weight(1f)) {
                Text("${s.city}, ${s.country}", style = MaterialTheme.typography.titleMedium, color = if (s.available) Aura.text else Aura.muted)
                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Pill(statusText(s), if (s.available) Aura.ok else Aura.warn)
                    if (s.available) Pill("Free", Aura.purple)
                    Pill(r.latencyMs?.let { "$it ms" } ?: "Latency n/a", if (r.latencyMs != null) Aura.cyan else Aura.muted)
                    if (r.recent) Pill("Recent", Aura.blue)
                }
                Spacer(Modifier.height(6.dp)); LoadBar(s.loadPercent, Modifier.fillMaxWidth()); Muted("${s.loadPercent}% busy", style = MaterialTheme.typography.labelMedium)
            }
            Column(horizontalAlignment = Alignment.End) {
                IconButton(onFav) { Icon(Icons.Default.Star, if (r.favorite) "Remove favourite" else "Add favourite", tint = if (r.favorite) Aura.warn else Aura.muted.copy(alpha = 0.5f)) }
                if (connected) Pill("Connected", Aura.cyan) else if (selected) Pill("Selected", Aura.cyan)
            }
        }
    }
}

private fun statusText(s: Server) = when {
    s.available -> "Available"; s.status == "MAINTENANCE" -> "Maintenance"; s.loadPercent >= 100 -> "Full"; else -> "Unavailable"
}

@Composable fun LoadingBlock() = Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Aura.cyan) }

@Composable
fun EmptyBlock(title: String, body: String) = Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(title, style = MaterialTheme.typography.titleLarge); Muted(body)
}

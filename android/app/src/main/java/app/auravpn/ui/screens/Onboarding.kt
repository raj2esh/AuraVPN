package app.auravpn.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.auravpn.domain.ConnectionState
import app.auravpn.ui.components.*
import app.auravpn.ui.theme.Aura
import kotlinx.coroutines.launch

private data class Page(val title: String, val body: String)

private val pages = listOf(
    Page("Welcome to AuraVPN", "A free VPN that encrypts your internet traffic between your phone and a VPN server, so people on the same Wi-Fi or mobile network can't read it."),
    Page("What a VPN does, and doesn't", "It hides your traffic from the local network and replaces your IP address with the server's.\n\nIt does not make you anonymous: the VPN provider can technically see your real IP address and the amount and timing of your traffic, and sites can still recognise you if you sign in."),
    Page("Our logging policy", "AuraVPN's service keeps only what is needed to run a tunnel: a temporary public key, the tunnel address and session times, deleted within 24 hours after a session ends. It is designed not to store your IP address, the sites you visit, DNS lookups or traffic.\n\nThe full text is in Settings › Privacy policy."),
    Page("Free, with limits", "AuraVPN is free, with no subscription and no ads. Capacity is limited and shared, so a location can be full or slow at busy times. We'll always tell you when something isn't available."),
    Page("Android's VPN permission", "To protect your traffic Android needs your OK to create a VPN connection. You'll see a system dialog the first time you connect, and a key icon in the status bar while the VPN is on. You can turn it off at any time."),
)

@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    val pager = rememberPagerState { pages.size }
    val scope = rememberCoroutineScope()
    var consent by remember { mutableStateOf(false) }
    val last = pager.currentPage == pages.lastIndex
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(24.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("AuraVPN", style = MaterialTheme.typography.titleLarge, color = Aura.cyan, modifier = Modifier.weight(1f))
        }
        HorizontalPager(pager, Modifier.weight(1f)) { i ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
                ConnectButton(ConnectionState.Disconnected, onClick = {}, size = 140.dp, modifier = Modifier.align(Alignment.CenterHorizontally))
                Spacer(Modifier.height(24.dp))
                Text(pages[i].title, style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(12.dp)); Muted(pages[i].body, style = MaterialTheme.typography.bodyLarge)
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.Center) {
            repeat(pages.size) { i -> Box(Modifier.padding(4.dp).size(if (i == pager.currentPage) 10.dp else 7.dp).clip(CircleShape).background(if (i == pager.currentPage) Aura.cyan else Aura.muted.copy(alpha = 0.4f))) }
        }
        if (last) Row(Modifier.fillMaxWidth().clickable { consent = !consent }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox(consent, { consent = it })
            Text("I understand how AuraVPN works and agree to the Terms and Privacy policy. I consent to AuraVPN creating a VPN connection when I tap Connect.", style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(12.dp))
        PrimaryButton(if (last) "Get started" else "Next", { if (last) onDone() else scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } }, Modifier.fillMaxWidth(), enabled = !last || consent)
    }
}



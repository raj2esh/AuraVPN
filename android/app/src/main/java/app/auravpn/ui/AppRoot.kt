package app.auravpn.ui

import androidx.compose.foundation.layout.padding
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.*
import app.auravpn.ui.screens.*
import app.auravpn.ui.theme.Aura
import app.auravpn.ui.theme.AuraBackground

private data class Tab(val route: String, val label: String, val icon: ImageVector)
private val tabs = listOf(Tab("home", "Home", Icons.Default.Home), Tab("locations", "Locations", Icons.Default.LocationOn), Tab("stats", "Statistics", Icons.Default.List), Tab("settings", "Settings", Icons.Default.Settings))

@Composable
fun AppRoot(vm: MainViewModel = hiltViewModel()) {
    val settings by vm.state.collectAsStateWithLifecycle()
    AuraBackground {
        val s = settings ?: return@AuraBackground          // nothing is drawn until preferences are known
        if (!s.onboarded) { OnboardingScreen(onDone = vm::finishOnboarding); return@AuraBackground }
        val nav = rememberNavController()
        val route = nav.currentBackStackEntryAsState().value?.destination?.route
        // At large font scales four labels cannot fit without breaking mid-word: show icons only (still labelled for TalkBack).
        val bigText = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
        Scaffold(containerColor = Color.Transparent, bottomBar = {
            if (tabs.any { it.route == route }) NavigationBar(containerColor = Color.Transparent) {
                tabs.forEach { t ->
                    NavigationBarItem(route == t.route, { nav.navigate(t.route) { popUpTo(nav.graph.findStartDestination().id) { saveState = true }; launchSingleTop = true; restoreState = true } },
                        icon = { Icon(t.icon, t.label) }, label = { Text(t.label, maxLines = 1, softWrap = false) }, alwaysShowLabel = !bigText,
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = Aura.cyan, selectedTextColor = Aura.cyan, indicatorColor = Aura.glass, unselectedIconColor = Aura.muted, unselectedTextColor = Aura.muted))
                }
            }
        }) { pad ->
            NavHost(nav, "home", Modifier.padding(bottom = pad.calculateBottomPadding())) {
                composable("home") { HomeScreen(onSettings = { nav.navigate("settings") }, onLocations = { nav.navigate("locations") }, onDetails = { nav.navigate("details") }) }
                composable("locations") { LocationsScreen(onPicked = { nav.navigate("home") { popUpTo("home") { inclusive = true } } }) }
                composable("stats") { StatsScreen() }
                composable("settings") { SettingsScreen(onDetails = { nav.navigate("details") }, onPrivacy = { nav.navigate("privacy") }, onTerms = { nav.navigate("terms") }) }
                composable("details") { DetailsScreen(onBack = { nav.popBackStack() }) }
                composable("privacy") { TextScreen("Privacy policy", Legal.PRIVACY) { nav.popBackStack() } }
                composable("terms") { TextScreen("Terms of service", Legal.TERMS) { nav.popBackStack() } }
            }
        }
    }
}

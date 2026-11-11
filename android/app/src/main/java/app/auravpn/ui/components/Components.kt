package app.auravpn.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.auravpn.domain.ConnectPhase
import app.auravpn.domain.ConnectionState
import app.auravpn.ui.theme.Aura

fun stateLabel(s: ConnectionState): String = when (s) {
    ConnectionState.Disconnected -> "Not connected"
    ConnectionState.Preparing -> "Preparing…"
    ConnectionState.AwaitingPermission -> "Waiting for permission"
    is ConnectionState.Connecting -> when (s.phase) {
        ConnectPhase.STARTING_TUNNEL -> "Starting secure tunnel…"
        ConnectPhase.WAITING_FOR_HANDSHAKE -> "Waiting for the server…"
        ConnectPhase.VERIFYING -> "Verifying connection…"
    }
    is ConnectionState.Connected -> "Protected"
    is ConnectionState.Reconnecting -> if (s.attempt > 0) "Reconnecting (attempt ${s.attempt})…" else "Reconnecting…"
    ConnectionState.Disconnecting -> "Disconnecting…"
    is ConnectionState.Error -> "Connection failed"
}

/** Wall-clock that ticks once a second ONLY while [active] and the screen is at least STARTED (no work in the background). */
@Composable
fun rememberTickingNow(active: Boolean): Long {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active, owner) {
        if (active) owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1_000) }
        }
    }
    return now
}

@Composable
fun GlassCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val base = modifier.clip(RoundedCornerShape(22.dp)).background(Aura.glass).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    Surface(color = Color.Transparent, shape = RoundedCornerShape(22.dp), border = BorderStroke(1.dp, Aura.glassBorder), modifier = base) { Column(Modifier.padding(16.dp), content = content) }
}

@Composable fun Muted(text: String, modifier: Modifier = Modifier, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium) = Text(text, modifier, color = Aura.muted, style = style)

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Box(modifier.heightIn(min = 52.dp).clip(RoundedCornerShape(26.dp))
        .background(if (enabled) Brush.horizontalGradient(listOf(Aura.purple, Aura.blue)) else Brush.horizontalGradient(listOf(Aura.muted.copy(alpha = 0.3f), Aura.muted.copy(alpha = 0.3f))))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = Color.White, textAlign = TextAlign.Center)
    }
}

@Composable
fun SoftButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) =
    OutlinedButton(onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = RoundedCornerShape(24.dp), border = BorderStroke(1.dp, Aura.glassBorder)) { Text(text, color = Aura.text) }

@Composable
fun Pill(text: String, color: Color, modifier: Modifier = Modifier) =
    Text(text, modifier.clip(CircleShape).background(color.copy(alpha = 0.16f)).padding(horizontal = 10.dp, vertical = 4.dp), color = color, style = MaterialTheme.typography.labelMedium)

@Composable
fun ErrorCard(title: String, detail: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    GlassCard(modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = Aura.danger)
        Spacer(Modifier.height(4.dp)); Muted(detail)
        action?.let { Spacer(Modifier.height(10.dp)); it() }
    }
}

@Composable
fun LoadBar(percent: Int, modifier: Modifier = Modifier) {
    val color = when { percent >= 90 -> Aura.danger; percent >= 70 -> Aura.warn; else -> Aura.ok }
    Box(modifier.height(6.dp).clip(CircleShape).background(Aura.glass)) { Box(Modifier.fillMaxHeight().fillMaxWidth(percent.coerceIn(0, 100) / 100f).clip(CircleShape).background(color)) }
}

/**
 * The big circular control. Everything it shows comes from the real [ConnectionState]; rings only animate while a
 * connection is being made or held, to keep GPU/battery use near zero otherwise.
 */
@Composable
fun ConnectButton(state: ConnectionState, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 220.dp) {
    val haptic = LocalHapticFeedback.current
    val busy = state is ConnectionState.Preparing || state is ConnectionState.Connecting || state is ConnectionState.Reconnecting || state is ConnectionState.Disconnecting || state is ConnectionState.AwaitingPermission
    val connected = state is ConnectionState.Connected
    val error = state is ConnectionState.Error
    val core = when { connected -> Aura.cyan; error -> Aura.danger; busy -> Aura.purple; else -> Aura.blue.copy(alpha = 0.55f) }
    val animatedCore by animateColorAsState(core, tween(500), label = "core")
    // Animations run only while the screen is actually visible: Choreographer keeps delivering frames to a stopped
    // activity, so an always-on infinite transition would burn CPU in the background for as long as the VPN is up.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    val active = (busy || connected) && visible
    var pulse = 0f; var spin = 0f
    if (active) {
        val t = rememberInfiniteTransition(label = "rings")
        val p by t.animateFloat(0f, 1f, infiniteRepeatable(tween(if (busy) 1400 else 2600, easing = LinearEasing), RepeatMode.Restart), label = "p")
        val sp by t.animateFloat(0f, 360f, infiniteRepeatable(tween(2200, easing = LinearEasing)), label = "s")
        pulse = p; spin = sp
    }
    val desc = "${stateLabel(state)}. " + if (connected || busy) "Double tap to disconnect" else "Double tap to connect"

    Box(modifier.size(size).semantics { contentDescription = desc; role = Role.Button }.clip(CircleShape).clickable { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onClick() }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val c = center; val r = this.size.minDimension / 2
            drawCircle(Brush.radialGradient(listOf(animatedCore.copy(alpha = if (active) 0.32f else 0.14f), Color.Transparent), c, r), radius = r, center = c)
            if (active) for (i in 0..1) {
                val p = (pulse + i * 0.5f) % 1f
                drawCircle(animatedCore.copy(alpha = (1f - p) * 0.35f), radius = r * (0.62f + 0.38f * p), center = c, style = Stroke(3f))
            }
            drawCircle(Aura.glassBorder, radius = r * 0.62f, center = c, style = Stroke(2f))
            drawCircle(Brush.radialGradient(listOf(animatedCore.copy(alpha = 0.95f), animatedCore.copy(alpha = 0.55f)), c, r * 0.6f), radius = r * 0.58f, center = c)
            if (busy && !connected) drawArc(Color.White.copy(alpha = 0.9f), spin, 70f, false, Offset(c.x - r * 0.62f, c.y - r * 0.62f), Size(r * 1.24f, r * 1.24f), style = Stroke(5f, cap = StrokeCap.Round))
            // power glyph
            val gr = r * 0.2f
            drawArc(Color.White, -60f, 300f, false, Offset(c.x - gr, c.y - gr + 3f), Size(gr * 2, gr * 2), style = Stroke(r * 0.045f, cap = StrokeCap.Round))
            drawLine(Color.White, Offset(c.x, c.y - gr * 1.25f), Offset(c.x, c.y), strokeWidth = r * 0.045f, cap = StrokeCap.Round)
        }
    }
}

package app.auravpn.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object Aura {
    val bgTop = Color(0xFF070A1A); val bgBottom = Color(0xFF14123A)
    val purple = Color(0xFF7C5CFF); val blue = Color(0xFF3B82F6); val cyan = Color(0xFF22D3EE)
    val text = Color(0xFFEAF0FF); val muted = Color(0xFF8B93B8); val danger = Color(0xFFFF6B7A); val warn = Color(0xFFFFC857); val ok = Color(0xFF34D399)
    val glass = Color(0x14FFFFFF); val glassBorder = Color(0x26FFFFFF)
}

private val scheme = darkColorScheme(
    primary = Aura.purple, onPrimary = Color.White, secondary = Aura.cyan, background = Aura.bgTop, onBackground = Aura.text,
    surface = Color(0xFF12163A), onSurface = Aura.text, surfaceVariant = Color(0xFF1B2050), onSurfaceVariant = Aura.muted, error = Aura.danger,
    outline = Color(0xFF3A4170),
)

private val type = Typography(
    displaySmall = TextStyle(fontWeight = FontWeight.Bold, fontSize = 32.sp, lineHeight = 38.sp),
    headlineSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 20.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp), bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp), labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 12.sp),
)

@Composable fun AuraTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, typography = type, content = content)

@Composable
fun AuraBackground(modifier: Modifier = Modifier.fillMaxSize(), content: @Composable () -> Unit) {
    Box(modifier.background(Brush.verticalGradient(listOf(Aura.bgTop, Aura.bgBottom))).drawBehind {
        drawCircle(Brush.radialGradient(listOf(Aura.purple.copy(alpha = 0.22f), Color.Transparent), Offset(size.width * 0.9f, size.height * 0.05f), size.width), radius = size.width, center = Offset(size.width * 0.9f, size.height * 0.05f))
        drawCircle(Brush.radialGradient(listOf(Aura.cyan.copy(alpha = 0.10f), Color.Transparent), Offset(size.width * 0.05f, size.height * 0.95f), size.width * 0.8f), radius = size.width * 0.8f, center = Offset(size.width * 0.05f, size.height * 0.95f))
    }) { androidx.compose.runtime.CompositionLocalProvider(LocalContentColor provides Aura.text) { content() } }
}

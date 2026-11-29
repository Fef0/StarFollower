package app.starfollower.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix

private val NightBlue = darkColorScheme(
    primary = Color(0xFF9DB4FF),
    onPrimary = Color(0xFF0A1030),
    primaryContainer = Color(0xFF26346E),
    onPrimaryContainer = Color(0xFFDDE3FF),
    secondary = Color(0xFFFFD27A),
    onSecondary = Color(0xFF2A1C00),
    tertiary = Color(0xFF8FE3C8),
    background = Color(0xFF000000),
    onBackground = Color(0xFFE3E5F0),
    surface = Color(0xFF0B0E1A),
    onSurface = Color(0xFFE3E5F0),
    surfaceVariant = Color(0xFF1A1F33),
    onSurfaceVariant = Color(0xFFB5BAD0),
    surfaceContainer = Color(0xFF10142A),
    surfaceContainerHigh = Color(0xFF161B33),
    outline = Color(0xFF3A4160),
    error = Color(0xFFFF8A80),
)

/** Astronomer's red: preserves dark adaptation (rods are almost blind to deep red). */
private val NightRed = darkColorScheme(
    primary = Color(0xFFE53935),
    onPrimary = Color(0xFF000000),
    primaryContainer = Color(0xFF3A0000),
    onPrimaryContainer = Color(0xFFFF6E6E),
    secondary = Color(0xFFB71C1C),
    onSecondary = Color(0xFF000000),
    tertiary = Color(0xFFC62828),
    background = Color(0xFF000000),
    onBackground = Color(0xFFD32F2F),
    surface = Color(0xFF080000),
    onSurface = Color(0xFFD32F2F),
    surfaceVariant = Color(0xFF1A0000),
    onSurfaceVariant = Color(0xFFB71C1C),
    surfaceContainer = Color(0xFF0E0000),
    surfaceContainerHigh = Color(0xFF140000),
    outline = Color(0xFF4A0000),
    error = Color(0xFFFF5252),
)

val LocalRedMode = staticCompositionLocalOf { false }

/** Colour matrix turning any image into red-only luminance (for the red night mode). */
val RedFilterMatrix = ColorMatrix(floatArrayOf(
    0.30f, 0.59f, 0.11f, 0f, 0f,
    0f, 0f, 0f, 0f, 0f,
    0f, 0f, 0f, 0f, 0f,
    0f, 0f, 0f, 1f, 0f,
))

@Composable
fun StarFollowerTheme(red: Boolean, content: @Composable () -> Unit) {
    val scheme: ColorScheme = if (red) NightRed else NightBlue
    androidx.compose.runtime.CompositionLocalProvider(LocalRedMode provides red) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}

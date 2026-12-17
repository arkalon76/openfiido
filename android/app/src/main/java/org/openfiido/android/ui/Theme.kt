package org.openfiido.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Extra colours not in the Material scheme. */
data class Signals(val good: Color, val warn: Color, val bad: Color, val muted: Color, val verified: Color, val documented: Color, val experimental: Color)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFFC8F031),
    onPrimary = Color(0xFF0B0D10),
    primaryContainer = Color(0xFF2B3410),
    onPrimaryContainer = Color(0xFFE4FF9A),
    secondary = Color(0xFF7FD6FF),
    onSecondary = Color(0xFF00131D),
    background = Color(0xFF0B0D10),
    onBackground = Color(0xFFF4F6F8),
    surface = Color(0xFF0B0D10),
    onSurface = Color(0xFFF4F6F8),
    surfaceVariant = Color(0xFF181C22),
    onSurfaceVariant = Color(0xFFB9C0CA),
    surfaceContainer = Color(0xFF15191E),
    surfaceContainerHigh = Color(0xFF1D2229),
    outline = Color(0xFF3A414B),
    error = Color(0xFFFF6B5E),
)

/** Sunlight: black on white, maximum contrast. */
private val SunScheme = lightColorScheme(
    primary = Color(0xFF2E4A00),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD8F78A),
    onPrimaryContainer = Color(0xFF111A00),
    secondary = Color(0xFF00507A),
    onSecondary = Color.White,
    background = Color.White,
    onBackground = Color.Black,
    surface = Color.White,
    onSurface = Color.Black,
    surfaceVariant = Color(0xFFEDEFF2),
    onSurfaceVariant = Color(0xFF22262B),
    surfaceContainer = Color(0xFFF1F3F5),
    surfaceContainerHigh = Color(0xFFE6E9ED),
    outline = Color(0xFF6A717B),
    error = Color(0xFFB3261E),
)

private val DarkSignals = Signals(Color(0xFF5BE38A), Color(0xFFFFC94A), Color(0xFFFF6B5E), Color(0xFF8A929C),
    Color(0xFF5BE38A), Color(0xFF7FD6FF), Color(0xFFFFC94A))
private val SunSignals = Signals(Color(0xFF006D2C), Color(0xFF8A5A00), Color(0xFFB3261E), Color(0xFF4A5058),
    Color(0xFF006D2C), Color(0xFF00507A), Color(0xFF8A5A00))

private val AppTypography = Typography(
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 17.sp),
    bodyMedium = TextStyle(fontSize = 15.sp),
    labelLarge = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
)

val LocalSignals = staticCompositionLocalOf { DarkSignals }

@Composable
fun OpenFiidoTheme(sunlight: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSignals provides if (sunlight) SunSignals else DarkSignals) {
        MaterialTheme(colorScheme = if (sunlight) SunScheme else DarkScheme, typography = AppTypography, content = content)
    }
}

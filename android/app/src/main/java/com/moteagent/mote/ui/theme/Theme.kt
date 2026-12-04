package com.moteagent.mote.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F6F6A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCEBE7),
    onPrimaryContainer = Color(0xFF173F3B),
    secondary = Color(0xFF9C5B5B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF6E2E1),
    onSecondaryContainer = Color(0xFF4A2426),
    background = Color(0xFFF6F4EE),
    onBackground = Color(0xFF202826),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF202826),
    surfaceVariant = Color(0xFFEDEAE2),
    onSurfaceVariant = Color(0xFF5C635F),
    outline = Color(0xFFD8D5CC),
    outlineVariant = Color(0xFFE6E2D8),
    error = Color(0xFFA3445E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF7E3E6),
    onErrorContainer = Color(0xFF4E1F2A),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9BC9C4),
    onPrimary = Color(0xFF10332F),
    primaryContainer = Color(0xFF244B47),
    onPrimaryContainer = Color(0xFFDCEBE7),
    secondary = Color(0xFFE7BBA0),
    secondaryContainer = Color(0xFF5A3A35),
    onSecondaryContainer = Color(0xFFF6E2E1),
    background = Color(0xFF121715),
    onBackground = Color(0xFFE5E9E6),
    surface = Color(0xFF1A211F),
    onSurface = Color(0xFFE5E9E6),
    surfaceVariant = Color(0xFF2A322F),
    onSurfaceVariant = Color(0xFFB8C2BD),
    outline = Color(0xFF3D4743),
    error = Color(0xFFE7A9B6),
    errorContainer = Color(0xFF4E1F2A),
    onErrorContainer = Color(0xFFF7E3E6),
)

@Composable
fun MoteTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}

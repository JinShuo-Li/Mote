package com.dotagent.dot.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF386665),
    onPrimary = Color.White,
    secondary = Color(0xFF895E42),
    surface = Color(0xFFF7F5EF),
    background = Color(0xFFF7F5EF),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9BC9C4),
    secondary = Color(0xFFE7BBA0),
)

@Composable
fun DotTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}

package com.thunderstream.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ThunderCyan = Color(0xFF00D4FF)
val ThunderBlue = Color(0xFF2979FF)
val ThunderNavy = Color(0xFF0B1020)
val ThunderSurface = Color(0xFF131A2E)
val ThunderSurfaceVariant = Color(0xFF1C2640)
val ThunderSuccess = Color(0xFF2EE59D)
val ThunderWarning = Color(0xFFFFB74D)
val ThunderError = Color(0xFFFF5C77)

private val ThunderDarkColorScheme = darkColorScheme(
    primary = ThunderCyan,
    onPrimary = Color(0xFF001F29),
    primaryContainer = Color(0xFF004D61),
    onPrimaryContainer = Color(0xFFB8EAFF),
    secondary = ThunderBlue,
    onSecondary = Color.White,
    background = ThunderNavy,
    onBackground = Color(0xFFEAF0FF),
    surface = ThunderSurface,
    onSurface = Color(0xFFEAF0FF),
    surfaceVariant = ThunderSurfaceVariant,
    onSurfaceVariant = Color(0xFFA7B4D1),
    error = ThunderError,
    onError = Color.White
)

@Composable
fun ThunderStreamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ThunderDarkColorScheme,
        content = content
    )
}

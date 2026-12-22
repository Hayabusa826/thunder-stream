package com.thunderstream.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val ThunderBg = Color(0xFF060A12)
val ThunderSidebar = Color(0xFF0A101D)
val ThunderSurface = Color(0xFF0D1524)
val ThunderCard = Color(0xFF131E33)
val ThunderCardHover = Color(0xFF1A2945)
val ThunderBorder = Color(0xFF1E2D4A)
val ThunderCyan = Color(0xFF00D4FF)
val ThunderViolet = Color(0xFF7C4DFF)
val ThunderGreen = Color(0xFF10E5A5)
val ThunderAmber = Color(0xFFFBBF24)
val ThunderRed = Color(0xFFFF5C77)

private val DesktopDarkScheme = darkColorScheme(
    primary = ThunderCyan,
    onPrimary = Color(0xFF001F29),
    primaryContainer = Color(0xFF004D61),
    onPrimaryContainer = Color(0xFFB8EAFF),
    secondary = ThunderViolet,
    onSecondary = Color.White,
    tertiary = ThunderGreen,
    background = ThunderBg,
    onBackground = Color(0xFFE6EEF8),
    surface = ThunderSurface,
    onSurface = Color(0xFFE6EEF8),
    surfaceVariant = ThunderCard,
    onSurfaceVariant = Color(0xFF93A6C4),
    outline = Color(0xFF283A5C),
    error = ThunderRed
)

private val DesktopTypography = Typography(
    headlineSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 22.sp),
    titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 18.sp),
    titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
    titleSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 13.sp),
    bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp),
    bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.sp),
    bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp),
    labelLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 13.sp),
    labelMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 12.sp),
    labelSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 11.sp)
)

@Composable
fun ThunderDesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DesktopDarkScheme,
        typography = DesktopTypography,
        content = content
    )
}

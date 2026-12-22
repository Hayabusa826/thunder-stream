package com.thunderstream.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.sp
import java.io.File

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

/**
 * Loads crisp Windows native Microsoft YaHei (msyh.ttc / msyhbd.ttc) for sharp CJK + Latin
 * rendering at fractional DPI scales (125% / 150%), falling back cleanly to system SansSerif.
 */
private val DesktopFontFamily: FontFamily by lazy {
    runCatching {
        val winDir = System.getenv("WINDIR")?.takeIf { it.isNotBlank() } ?: "C:\\Windows"
        val fontsDir = File(winDir, "Fonts")
        val regular = File(fontsDir, "msyh.ttc").takeIf { it.exists() }
        val bold = File(fontsDir, "msyhbd.ttc").takeIf { it.exists() }
        val light = File(fontsDir, "msyhl.ttc").takeIf { it.exists() }
        val list = buildList {
            if (light != null) add(Font(light, FontWeight.Light))
            if (regular != null) {
                add(Font(regular, FontWeight.Normal))
                add(Font(regular, FontWeight.Medium))
            }
            if (bold != null) {
                add(Font(bold, FontWeight.SemiBold))
                add(Font(bold, FontWeight.Bold))
            }
        }
        if (list.isNotEmpty()) FontFamily(list) else FontFamily.SansSerif
    }.getOrDefault(FontFamily.SansSerif)
}

private val DesktopTypography: Typography by lazy {
    Typography(
        headlineSmall = TextStyle(fontFamily = DesktopFontFamily, fontWeight = FontWeight.Bold, fontSize = 22.sp),
        titleLarge = TextStyle(fontFamily = DesktopFontFamily, fontWeight = FontWeight.Bold, fontSize = 18.sp),
        titleMedium = TextStyle(fontFamily = DesktopFontFamily, fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
        titleSmall = TextStyle(fontFamily = DesktopFontFamily, fontWeight = FontWeight.SemiBold, fontSize = 13.sp),
        bodyLarge = TextStyle(fontFamily = DesktopFontFamily, fontSize = 14.sp),
        bodyMedium = TextStyle(fontFamily = DesktopFontFamily, fontSize = 13.sp),
        bodySmall = TextStyle(fontFamily = DesktopFontFamily, fontSize = 12.sp),
        labelLarge = TextStyle(fontFamily = DesktopFontFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp),
        labelMedium = TextStyle(fontFamily = DesktopFontFamily, fontWeight = FontWeight.Medium, fontSize = 12.sp),
        labelSmall = TextStyle(fontFamily = DesktopFontFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp)
    )
}

@Composable
fun ThunderDesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DesktopDarkScheme,
        typography = DesktopTypography,
        content = content
    )
}

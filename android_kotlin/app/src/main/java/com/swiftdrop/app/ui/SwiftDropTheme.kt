package com.swiftdrop.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

enum class AppThemeMode(val label: String) {
    AUTO("Auto"),
    LIGHT("Light"),
    DARK("Dark")
}

data class GlassPalette(
    val isDark: Boolean,
    val backgroundBase: Color,
    val blobPrimary: Color,
    val blobSecondary: Color,
    val blobTertiary: Color,
    val glassSurface: Color,
    val glassSurfaceElevated: Color,
    val glassBorder: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val adbTint: Color,
    val wifiTint: Color,
    val successTint: Color,
    val errorTint: Color,
    val segmentTrack: Color,
    val segmentThumb: Color
)

private val BlackGlassPalette = GlassPalette(
    isDark = true,
    backgroundBase = Color(0xFF0A0B0E),
    blobPrimary = Color(0x46FF6B1A),
    blobSecondary = Color(0x3638BDF8),
    blobTertiary = Color(0x2E30D158),
    glassSurface = Color(0x9C1F2024),
    glassSurfaceElevated = Color(0xB828292E),
    glassBorder = Color(0x44FFFFFF),
    textPrimary = Color(0xFFF5F5F7),
    textSecondary = Color(0xFFB4B4BD),
    accent = Color(0xFFFF6B1A), // Tactile Liquid Glass Orange
    adbTint = Color(0xFF30D158),
    wifiTint = Color(0xFFFF6B1A),
    successTint = Color(0xFF30D158),
    errorTint = Color(0xFFFF453A),
    segmentTrack = Color(0x78151619),
    segmentThumb = Color(0xCC383A40)
)

private val LightGlassPalette = GlassPalette(
    isDark = false,
    backgroundBase = Color(0xFFECEDF2),
    blobPrimary = Color(0x44FF6B1A),
    blobSecondary = Color(0x3238BDF8),
    blobTertiary = Color(0x2C34C759),
    glassSurface = Color(0xD8FFFFFF),
    glassSurfaceElevated = Color(0xECFFFFFF),
    glassBorder = Color(0x28FFFFFF),
    textPrimary = Color(0xFF141416),
    textSecondary = Color(0xFF52525B),
    accent = Color(0xFFFF5E1A),
    adbTint = Color(0xFF28CD41),
    wifiTint = Color(0xFFFF5E1A),
    successTint = Color(0xFF28CD41),
    errorTint = Color(0xFFFF3B30),
    segmentTrack = Color(0x18000000),
    segmentThumb = Color(0xFFFFFFFF)
)

val LocalGlassPalette = staticCompositionLocalOf { BlackGlassPalette }

@Composable
fun SwiftDropTheme(
    themeMode: AppThemeMode = AppThemeMode.AUTO,
    content: @Composable () -> Unit
) {
    val useDark = when (themeMode) {
        AppThemeMode.AUTO -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }
    val palette = if (useDark) BlackGlassPalette else LightGlassPalette
    val colorScheme = if (useDark) {
        darkColorScheme(
            primary = palette.accent,
            background = palette.backgroundBase,
            surface = palette.glassSurface,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            background = palette.backgroundBase,
            surface = palette.glassSurface,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    }

    CompositionLocalProvider(LocalGlassPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}

package com.quickdrop.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Minimalist monochrome + restrained semantic accents
val MinimalAccent = Color(0xFF007AFF)
val MinimalSuccess = Color(0xFF24A148)
val MinimalDanger = Color(0xFFD93025)

val HairlineLight = Color(0xFFEAEAEF)
val HairlineDark = Color(0xFF27272A)

private val LightColors = lightColorScheme(
    primary = Color(0xFF111113),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF0F0F3),
    onPrimaryContainer = Color(0xFF111113),
    secondary = MinimalAccent,
    background = Color(0xFFFAFAFC),
    surface = Color.White,
    onBackground = Color(0xFF111113),
    onSurface = Color(0xFF111113),
    surfaceVariant = Color(0xFFF2F2F6),
    onSurfaceVariant = Color(0xFF71717A),
    outline = HairlineLight,
    error = MinimalDanger
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFF4F4F5),
    onPrimary = Color(0xFF09090B),
    primaryContainer = Color(0xFF27272A),
    onPrimaryContainer = Color(0xFFF4F4F5),
    secondary = Color(0xFF3B99FC),
    background = Color(0xFF09090B),
    surface = Color(0xFF141417),
    onBackground = Color(0xFFF4F4F5),
    onSurface = Color(0xFFF4F4F5),
    surfaceVariant = Color(0xFF1E1E22),
    onSurfaceVariant = Color(0xFFA1A1AA),
    outline = HairlineDark,
    error = Color(0xFFF87171)
)

@Composable
fun QuickDropTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}

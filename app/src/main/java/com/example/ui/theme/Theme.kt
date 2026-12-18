package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val McggDarkColorScheme = darkColorScheme(
    primary = McggGold,
    onPrimary = McggVoid,
    primaryContainer = McggSurfaceElevated,
    onPrimaryContainer = McggGoldSoft,
    secondary = McggCyan,
    onSecondary = McggVoid,
    secondaryContainer = McggSurfaceElevated,
    onSecondaryContainer = McggCyanSoft,
    tertiary = McggEmerald,
    onTertiary = McggVoid,
    background = McggVoid,
    onBackground = McggTextPrimary,
    surface = McggSurface,
    onSurface = McggTextPrimary,
    surfaceVariant = McggSurfaceElevated,
    onSurfaceVariant = McggTextSecondary,
    error = McggRose,
    onError = McggTextPrimary,
    outline = McggOutline
)

@Composable
fun McggPredictorTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = McggDarkColorScheme,
        typography = Typography,
        content = content
    )
}

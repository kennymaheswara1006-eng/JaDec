package com.jadec.shinuan.ecc.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val JaDecDarkColorScheme = darkColorScheme(
    primary = JaDecColors.CyanPrimary,
    onPrimary = JaDecColors.OnCyan,
    primaryContainer = JaDecColors.CyanContainer,
    onPrimaryContainer = JaDecColors.CyanPrimary,
    secondary = JaDecColors.EmeraldSecondary,
    onSecondary = JaDecColors.OnEmerald,
    secondaryContainer = JaDecColors.EmeraldContainer,
    onSecondaryContainer = JaDecColors.EmeraldSecondary,
    tertiary = JaDecColors.AmberSyntax,
    background = JaDecColors.SlateDeepBg,
    onBackground = JaDecColors.TextPrimary,
    surface = JaDecColors.SlateSurface,
    onSurface = JaDecColors.TextPrimary,
    surfaceVariant = JaDecColors.SlateElevated,
    onSurfaceVariant = JaDecColors.TextSecondary,
    surfaceContainerLowest = JaDecColors.SlateDeepBg,
    surfaceContainerLow = JaDecColors.SlateSurface,
    surfaceContainer = JaDecColors.SlateElevated,
    surfaceContainerHigh = JaDecColors.SlateHighest,
    outline = JaDecColors.SlateBorder,
    outlineVariant = JaDecColors.SlateBorder,
    error = JaDecColors.CoralError,
    errorContainer = JaDecColors.CoralContainer,
    onErrorContainer = JaDecColors.CoralError
)

private val JaDecShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun JaDecTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = JaDecDarkColorScheme,
        typography = JaDecTypography,
        shapes = JaDecShapes,
        content = content
    )
}

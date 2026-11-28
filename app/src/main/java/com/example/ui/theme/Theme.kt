package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val PassiveDarkColorScheme = darkColorScheme(
    primary = AmberGold,
    onPrimary = ObsidianBg,
    primaryContainer = AmberGoldContainer,
    onPrimaryContainer = OnAmberGoldContainer,
    secondary = ElectricCyan,
    onSecondary = ObsidianBg,
    secondaryContainer = ElectricCyanContainer,
    onSecondaryContainer = OnElectricCyanContainer,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianSurfaceVariant,
    onSurfaceVariant = TextSecondary,
    outline = ObsidianOutline,
    error = FerrousCrimson,
    onError = TextPrimary,
    errorContainer = FerrousCrimsonContainer,
    onErrorContainer = TextPrimary
)

@Composable
fun PassiveReceiverTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PassiveDarkColorScheme,
        typography = PassiveTypography,
        content = content
    )
}

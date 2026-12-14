package io.github.stopthinkingman.kirok.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.compositeOver
import io.github.stopthinkingman.kirok.data.prefs.ThemeMode

/**
 * App theme: Astryx tokens mapped onto Material 3. Dynamic (wallpaper) color is intentionally off, so the app
 * looks the same on every device. M3 components keep working but take their colors/shapes from the tokens.
 */
@Composable
fun KirokTheme(mode: ThemeMode = ThemeMode.SYSTEM, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = if (dark) DarkGtColors else LightGtColors
    val type = GtType()
    CompositionLocalProvider(LocalGtColors provides colors, LocalGtType provides type) {
        MaterialTheme(colorScheme = colors.toScheme(), typography = type.toMaterial(), shapes = GtShapes.material, content = content)
    }
}

/** Shorthand: `Gt.colors.accent`, `Gt.type.h2`. */
object Gt {
    val colors: GtColors @Composable @ReadOnlyComposable get() = LocalGtColors.current
    val type: GtType @Composable @ReadOnlyComposable get() = LocalGtType.current
}

private fun GtColors.toScheme(): ColorScheme {
    val muted = mutedOpaque
    val accentContainer = accentMuted.compositeOver(bgSurface)
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = accent, onPrimary = onAccent,
        primaryContainer = accentContainer, onPrimaryContainer = textAccent,
        inversePrimary = textAccent,
        // secondary/tertiary = primary so no stray hue leaks in from M3 defaults
        secondary = accent, onSecondary = onAccent, secondaryContainer = accentContainer, onSecondaryContainer = textAccent,
        tertiary = accent, onTertiary = onAccent, tertiaryContainer = accentContainer, onTertiaryContainer = textAccent,
        background = bgBody, onBackground = textPrimary,
        surface = bgSurface, onSurface = textPrimary,
        surfaceVariant = muted, onSurfaceVariant = textSecondary,
        surfaceTint = bgSurface,
        surfaceBright = bgSurface, surfaceDim = bgBody,
        surfaceContainerLowest = bgSurface, surfaceContainerLow = bgSurface, surfaceContainer = bgSurface,
        surfaceContainerHigh = bgPopover, surfaceContainerHighest = bgPopover,
        inverseSurface = textPrimary, inverseOnSurface = bgSurface,
        outline = borderControl, outlineVariant = borderOpaque,
        error = error, onError = onError, errorContainer = errorMuted.compositeOver(bgSurface), onErrorContainer = textRed,
        scrim = scrim,
    )
}

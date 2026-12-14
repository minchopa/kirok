package io.github.stopthinkingman.kirok.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Astryx touch scale (base 16, ratio 1.1736) on a 4dp line grid. System font (One UI Sans on Galaxy);
 * only weights 400/500/600 are used. Numbers that change while you watch use [tnum].
 */
@Immutable
data class GtType(
    val display: TextStyle = TextStyle(fontSize = 30.sp, lineHeight = 36.sp, fontWeight = W600),
    val h1: TextStyle = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = W600),
    val h2: TextStyle = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = W600),
    val h3: TextStyle = TextStyle(fontSize = 19.sp, lineHeight = 24.sp, fontWeight = W600),
    val bodyLarge: TextStyle = TextStyle(fontSize = 17.sp, lineHeight = 26.sp, fontWeight = W400),
    val body: TextStyle = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = W400),
    val label: TextStyle = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = W500),
    val supporting: TextStyle = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = W400),
    val caption: TextStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = W500),
) {
    companion object {
        val W400 = FontWeight.Normal
        val W500 = FontWeight.Medium
        val W600 = FontWeight.SemiBold
    }
}

/** Tabular (fixed width) digits: timers, money, counts. */
fun TextStyle.tnum(): TextStyle = copy(fontFeatureSettings = "tnum")

fun TextStyle.semibold(): TextStyle = copy(fontWeight = GtType.W600)
fun TextStyle.medium(): TextStyle = copy(fontWeight = GtType.W500)

val LocalGtType = staticCompositionLocalOf { GtType() }

internal fun GtType.toMaterial(): Typography = Typography(
    headlineLarge = display,
    headlineMedium = h1,
    headlineSmall = h1,
    titleLarge = h2,
    titleMedium = h3,
    titleSmall = label,
    bodyLarge = bodyLarge,
    bodyMedium = body,
    bodySmall = supporting,
    labelLarge = label,
    labelMedium = supporting.medium(),
    labelSmall = caption,
)

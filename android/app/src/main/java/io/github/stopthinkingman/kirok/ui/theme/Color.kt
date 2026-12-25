package io.github.stopthinkingman.kirok.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

/**
 * Astryx core tokens (facebook/astryx `packages/core/src/theme/tokens.stylex.ts`) ported to Compose.
 * Astryx `#RRGGBBAA` → Compose `0xAARRGGBB`. Color literals live only in this file (V2_UX_PLAN §2.2).
 */
@Immutable
data class GtColors(
    val isDark: Boolean,
    val bgBody: Color,
    val bgSurface: Color,
    val bgCard: Color,
    val bgPopover: Color,
    val bgMuted: Color,
    val overlayPressed: Color,
    val scrim: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textDisabled: Color,
    val accent: Color,
    val onAccent: Color,
    val accentMuted: Color,
    val textAccent: Color,
    val border: Color,
    val borderEmphasized: Color,
    val borderControl: Color,
    val success: Color,
    val warning: Color,
    val onWarning: Color,
    val error: Color,
    val onError: Color,
    val successMuted: Color,
    val warningMuted: Color,
    val errorMuted: Color,
    val infoMuted: Color,
    /** Strong text on the muted status backgrounds (Astryx `--color-text-{green,yellow,red,blue}`). */
    val textGreen: Color,
    val textYellow: Color,
    val textRed: Color,
    val textBlue: Color,
    val skeleton: Color,
    /** Categorical palette (speakers, mind map branches), separate values per theme. */
    val categorical: List<Color>,
) {
    /** [bgMuted] composited over the body: an opaque color for M3 slots that cannot take alpha. */
    val mutedOpaque: Color get() = bgMuted.compositeOver(bgBody)
    val borderOpaque: Color get() = border.compositeOver(bgCard)

    fun speaker(index: Int): Color = categorical[Math.floorMod(index, categorical.size)]
}

val LightGtColors = GtColors(
    isDark = false,
    bgBody = Color(0xFFF1F4F7),
    bgSurface = Color(0xFFFFFFFF),
    bgCard = Color(0xFFFFFFFF),
    bgPopover = Color(0xFFFFFFFF),
    bgMuted = Color(0x0C053659),
    overlayPressed = Color(0x19053659),
    scrim = Color(0x66011228),
    textPrimary = Color(0xFF0A1317),
    textSecondary = Color(0xFF445564),
    textDisabled = Color(0xFFA4B0BC),
    accent = Color(0xFF0064E0),
    onAccent = Color(0xFFFFFFFF),
    accentMuted = Color(0x330082FB),
    textAccent = Color(0xFF0064E0),
    border = Color(0x19053659),
    borderEmphasized = Color(0xFFCCD3DB),
    borderControl = Color(0xFF878D95),
    success = Color(0xFF0D8626),
    warning = Color(0xFFE9AF08),
    onWarning = Color(0xFF0A1317),
    error = Color(0xFFE3193B),
    onError = Color(0xFFFFFFFF),
    successMuted = Color(0x330D8626),
    warningMuted = Color(0x33E9AF08),
    errorMuted = Color(0x33E3193B),
    infoMuted = Color(0x330082FB),
    textGreen = Color(0xFF09441F),
    textYellow = Color(0xFF753F07),
    textRed = Color(0xFF7B0210),
    textBlue = Color(0xFF042F97),
    skeleton = Color(0x14053659),
    categorical = listOf(
        Color(0xFF0064E0), Color(0xFFC2185B), Color(0xFF0D8626), Color(0xFFE9690B),
        Color(0xFF5B08D8), Color(0xFF009688), Color(0xFF00ACC1), Color(0xFFD31130),
    ),
)

val DarkGtColors = GtColors(
    isDark = true,
    bgBody = Color(0xFF111112),
    bgSurface = Color(0xFF1F1F22),
    bgCard = Color(0xFF1F1F22),
    bgPopover = Color(0xFF28292C),
    bgMuted = Color(0x7F111112),
    overlayPressed = Color(0x19FFFFFF),
    scrim = Color(0x99111112),
    textPrimary = Color(0xFFDFE2E5),
    textSecondary = Color(0xFFB0B5BB),
    textDisabled = Color(0xFF6F747C),
    accent = Color(0xFF0171E3),
    onAccent = Color(0xFFFFFFFF),
    accentMuted = Color(0x3F0082FB),
    textAccent = Color(0xFF3E9EFB),
    border = Color(0x19F2F4F6),
    borderEmphasized = Color(0xFF494D53),
    borderControl = Color(0xFF666A70),
    success = Color(0xFF0D8626),
    warning = Color(0xFFF2C00B),
    onWarning = Color(0xFF0A1317),
    error = Color(0xFFF5394F),
    onError = Color(0xFF0A1317),
    successMuted = Color(0x3F0D8626),
    warningMuted = Color(0x3FF2C00B),
    errorMuted = Color(0x3FF5394F),
    infoMuted = Color(0x3F0082FB),
    textGreen = Color(0xFFA5F690),
    textYellow = Color(0xFFFBCE03),
    textRed = Color(0xFFFFB2B8),
    textBlue = Color(0xFFAFD7FF),
    skeleton = Color(0x1FF2F4F6),
    categorical = listOf(
        Color(0xFF2694FE), Color(0xFFEC407A), Color(0xFF26A756), Color(0xFFFB8C00),
        Color(0xFF7952FF), Color(0xFF26A69A), Color(0xFF26C6DA), Color(0xFFE3193B),
    ),
)

val LocalGtColors = staticCompositionLocalOf { LightGtColors }

/**
 * iOS "Inset Grouped" settings palette (iOS Settings style tokens): grouped background, card, 0.5dp separator, secondary
 * text (section headers, footers, row values), link/back tint, switch-on blue and the icon badge tints.
 */
@Immutable
data class GtGroupedColors(
    val background: Color,
    val card: Color,
    val separator: Color,
    val header: Color,
    val link: Color,
    val switchOn: Color,
    val chevron: Color,
    val blue: Color,
    val indigo: Color,
    val purple: Color,
    val orange: Color,
    val green: Color,
    val slateBlue: Color,
    val teal: Color,
    val gray: Color,
    val slate: Color,
    val summaryStart: Color,
    val summaryEnd: Color,
    /** Rounded background of the open category in the two-pane layout. */
    val selected: Color,
    /** Floating search field over the category list. */
    val floating: Color,
    /** Short flash on the row a search result leads to. */
    val flash: Color,
)

private val badgeTints = GtGroupedColors(
    background = Color.Unspecified, card = Color.Unspecified, separator = Color.Unspecified, header = Color.Unspecified,
    link = Color.Unspecified, switchOn = Color(0xFF2F7BF6), chevron = Color(0xFF99999F),
    blue = Color(0xFF007AFF), indigo = Color(0xFF5856D6), purple = Color(0xFF9055EC), orange = Color(0xFFFF8422),
    green = Color(0xFF27AD65), slateBlue = Color(0xFF5265DB), teal = Color(0xFF199AC7), gray = Color(0xFF85858D),
    slate = Color(0xFF637384), summaryStart = Color(0xFF706AFF), summaryEnd = Color(0xFF3751E5),
    selected = Color.Unspecified, floating = Color.Unspecified, flash = Color(0x332F7BF6),
)

val LightGroupedColors = badgeTints.copy(
    background = Color(0xFFF2F2F7), card = Color(0xFFFFFFFF), separator = Color(0xFFDEDEE3),
    header = Color(0xFF55555C), link = Color(0xFF006ADD), selected = Color(0xFFE2E2E7), floating = Color(0xFFFFFFFF),
)

val DarkGroupedColors = badgeTints.copy(
    background = Color(0xFF000000), card = Color(0xFF1C1C1E), separator = Color(0xFF38383B),
    header = Color(0xFFAFAFB7), link = Color(0xFF54AAFF), selected = Color(0xFF2E2E32), floating = Color(0xFF2A2A2D),
)

val GtColors.grouped: GtGroupedColors get() = if (isDark) DarkGroupedColors else LightGroupedColors

/** Switch "on" track override; settings screens provide their own blue, everything else keeps the accent. */
val LocalSwitchOnColor = staticCompositionLocalOf<Color?> { null }

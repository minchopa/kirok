package io.github.stopthinkingman.kirok.ui.theme

import androidx.compose.ui.unit.dp

/** 4dp grid (Astryx `--spacing-*`) and the layout constants of V2_UX_PLAN §2.4. */
object GtSpace {
    val xxs = 2.dp
    val xs = 4.dp
    val s6 = 6.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
    val x3 = 32.dp
    val x4 = 40.dp
    val x5 = 48.dp

    /** Screen side gutter (16 on narrow cover screens). */
    val gutter = 20.dp
    val gutterNarrow = 16.dp
    val cardPadding = 16.dp
    val cardGap = 12.dp
    val sectionGap = 24.dp
    val border = 1.dp

    /** Content never stretches wider than this (Fold inner screen, tablets). */
    val maxContentWidth = 640.dp
    /** Window width from which home shows list + detail side by side. */
    val twoPaneMinWidth = 600.dp
    val listPaneWidth = 320.dp

    /** Visible control heights; touch targets stay ≥ 48dp. */
    val controlSm = 36.dp
    val controlMd = 44.dp
    val controlLg = 52.dp
    val touch = 48.dp
}

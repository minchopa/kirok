package io.github.stopthinkingman.kirok.ui.components

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.TopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/**
 * exitUntilCollapsed for every LargeTopAppBar of the app. Material saves how far the bar is collapsed in pixels: after
 * the display density gets smaller those are more than the bar is high, and the app crashes on a negative height.
 * Here the collapsed share is saved instead, which means the same at every density.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun largeTopBarBehavior(): TopAppBarScrollBehavior {
    val density = LocalDensity.current
    val state = rememberSaveable(saver = LargeTopBar.saver(density)) { LargeTopBar.state(density, 0f, 0f) }
    return TopAppBarDefaults.exitUntilCollapsedScrollBehavior(state)
}

@OptIn(ExperimentalMaterial3Api::class)
internal object LargeTopBar {
    /** [collapsed]: 0 for the large title, 1 for the small one. [contentDp]: how far the content went under the bar. */
    fun state(density: Density, collapsed: Float, contentDp: Float): TopAppBarState = with(density) {
        // The same subtraction as in LargeTopAppBar, so that the fully collapsed bar is exactly 0 high.
        val limit = TopAppBarDefaults.LargeAppBarCollapsedHeight.toPx() - TopAppBarDefaults.LargeAppBarExpandedHeight.toPx()
        TopAppBarState(limit, limit * collapsed.coerceIn(0f, 1f), contentDp * this.density)
    }

    fun saver(density: Density): Saver<TopAppBarState, *> = listSaver<TopAppBarState, Float>(
        save = { listOf(it.collapsedFraction, it.contentOffset / density.density) },
        restore = { state(density, it[0], it[1]) },
    )
}

package io.github.stopthinkingman.kirok.ui.settings

import android.app.Activity
import android.graphics.Rect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity

/**
 * One or two panes, and where the line between them goes. Pure: unit tested. All sizes in dp.
 *
 * Two panes need [MIN_WIDTH]: twice 320, the narrowest phone the app supports, so that neither pane is ever narrower than
 * a whole phone screen. An unfolded book-style foldable is 673-707 wide upright and more when turned, tablets start at 800.
 * A folded phone turned on its side is wide enough too, but its display is less than [MIN_DISPLAY_SIDE] high and stays
 * with one pane. In split screen the width of the app's own window decides.
 *
 * The fold runs through the middle of the display. Unfolded foldables are nearly square, tablets (16:10) are not: on a
 * display below [FOLDABLE_RATIO] the panes meet in the middle, with [HINGE_GAP] free, so the fold crosses no text and no
 * switch. A fold that lies horizontally after turning the device cannot be avoided this way: the panes scroll over it.
 */
object SettingsPanes {
    const val MIN_WIDTH = 640f
    const val MIN_DISPLAY_SIDE = 480f
    const val MIN_PANE = 300f
    const val FOLDABLE_RATIO = 1.5f
    const val HINGE_GAP = 16f
    const val MAX_LIST = 400f
    const val MAX_DETAIL = 840

    /** The app window inside the display, in dp. */
    data class Window(val left: Float, val width: Float, val displayWidth: Float, val displayHeight: Float)

    /** Width of the category list including half of the gap, or null for one pane. */
    fun listWidth(w: Window): Float? {
        val short = minOf(w.displayWidth, w.displayHeight)
        if (w.width < MIN_WIDTH || short < MIN_DISPLAY_SIDE) return null
        val fold = w.displayWidth / 2 - w.left
        val foldable = maxOf(w.displayWidth, w.displayHeight) / short < FOLDABLE_RATIO
        if (foldable && fold >= MIN_PANE && w.width - fold >= MIN_PANE) return fold
        return (w.width * 0.4f).coerceIn(320f, MAX_LIST)
    }
}

/** The window of this activity. The platform's own metrics: no library is needed for them from Android 11 on. */
@Composable
internal fun rememberSettingsWindow(widthDp: Float): SettingsPanes.Window {
    val activity = LocalContext.current as? Activity
    val density = LocalDensity.current.density
    val configuration = LocalConfiguration.current
    return remember(activity, density, configuration, widthDp) {
        val own = activity?.windowManager?.currentWindowMetrics?.bounds ?: Rect()
        val display = activity?.windowManager?.maximumWindowMetrics?.bounds ?: Rect()
        if (display.isEmpty) SettingsPanes.Window(0f, widthDp, widthDp, configuration.screenHeightDp.toFloat())
        else SettingsPanes.Window((own.left - display.left) / density, widthDp, display.width() / density, display.height() / density)
    }
}

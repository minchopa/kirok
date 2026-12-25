package io.github.stopthinkingman.kirok.ui.settings

import android.app.Activity
import android.graphics.Rect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity

/**
 * One or two panes, and where they go. For every screen with a list beside its content. Pure: unit tested. All sizes in dp.
 *
 * Two panes need [MIN_WIDTH]. An unfolded book-style foldable is 673-707 wide upright and more when turned, tablets start at
 * 800. A folded phone turned on its side is wide enough too, but its display is less than [MIN_DISPLAY_SIDE] high and stays
 * with one pane. In split screen the width of the app's own window decides.
 *
 * The proportions are those of the settings of Samsung phones, measured on an unfolded foldable: parts of the window's width.
 * The fold is not avoided, there as here.
 */
object SettingsPanes {
    const val MIN_WIDTH = 640f
    const val MIN_DISPLAY_SIDE = 480f
    const val MAX_DETAIL = 840

    /** Where the cards of the right pane start. */
    const val DETAIL_START = 0.41f
    /** Space at both sides of the cards of the right pane, in dp: the pane itself starts this much before [DETAIL_START]. */
    const val DETAIL_MARGIN = 12f
    /** The rows of the list, with the mark of the open one, go from here … */
    const val ROW_START = 0.031f
    /** … to here. */
    const val ROW_END = 0.38f
    /** Icons and dividers of the list are this much further in than its rows, at both sides. */
    const val ROW_INSET = 0.0165f
    /** Cards of the list start at the icons and end here, a little after the dividers. */
    const val CARD_END = 0.3705f
    private const val SEARCH_CENTER = 0.2053f
    private const val SEARCH_WIDTH = 0.2235f
    private const val MIN_SEARCH = 180f
    /** From this width on the list no longer grows with the window: its texts are short. */
    const val MAX_SHARED = 1200f

    /** The app window inside the display, in dp. */
    data class Window(val left: Float, val width: Float, val displayWidth: Float, val displayHeight: Float) {
        /** The width the parts above are taken of. */
        val shared: Float get() = minOf(width, MAX_SHARED)
    }

    /** Width of the left pane, or null for one pane. The right pane starts here, its cards [DETAIL_MARGIN] later. */
    fun listWidth(w: Window): Float? {
        if (w.width < MIN_WIDTH || minOf(w.displayWidth, w.displayHeight) < MIN_DISPLAY_SIDE) return null
        return w.shared * DETAIL_START - DETAIL_MARGIN
    }

    /** The left pane of the settings, from its left edge. The search field is centered over the rows. */
    data class ListPane(val width: Float, val rowStart: Float, val rowEnd: Float, val inset: Float, val cardEnd: Float, val searchStart: Float, val searchWidth: Float)

    fun listPane(w: Window): ListPane? {
        val width = listWidth(w) ?: return null
        val search = maxOf(w.shared * SEARCH_WIDTH, MIN_SEARCH)
        return ListPane(width, w.shared * ROW_START, w.shared * ROW_END, w.shared * ROW_INSET, w.shared * CARD_END, w.shared * SEARCH_CENTER - search / 2, search)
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

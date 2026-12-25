package io.github.stopthinkingman.kirok.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.ui.settings.SettingsPanes
import io.github.stopthinkingman.kirok.ui.settings.rememberSettingsWindow
import io.github.stopthinkingman.kirok.ui.theme.Gt

/**
 * The list of recordings beside a recording. Pure: unit tested. Where the settings have two panes, the line between them,
 * the outer margin and the start of the right content are those of [SettingsPanes], so nothing moves on the way between
 * the two. A window that is too small for that but [MIN_WIDTH] wide (a phone on its side) keeps the list of [SMALL_LIST].
 */
internal object RecordingPanes {
    const val MIN_WIDTH = 600f
    const val SMALL_LIST = 320f

    /** The space that the list and a recording leave at their sides themselves. */
    const val OWN_MARGIN = 16f

    /**
     * [list]: width of the left pane. [start]: space before the list, on top of its own. [end]: space after the cards.
     * [widen]: a recording is laid out this much wider at both sides. [shared]: the panes are those of the settings.
     */
    data class Panes(val list: Float, val start: Float, val end: Float, val widen: Float, val shared: Boolean)

    fun of(w: SettingsPanes.Window): Panes? {
        val pane = SettingsPanes.listPane(w)
        return when {
            // The cards go where those of the settings list go.
            pane != null -> Panes(
                pane.width, start = (pane.rowStart + pane.inset - OWN_MARGIN).coerceAtLeast(0f), end = pane.width - pane.cardEnd,
                widen = OWN_MARGIN - SettingsPanes.DETAIL_MARGIN, shared = true,
            )
            w.width >= MIN_WIDTH -> Panes(SMALL_LIST, 0f, OWN_MARGIN, 0f, false)
            else -> null
        }
    }
}

/**
 * [list] and [content] side by side, or in one pane only one of them. Both places are always there: saved state is found by
 * its place, which must not depend on the layout.
 */
@Composable
internal fun RecordingPanesLayout(
    list: @Composable (RecordingPanes.Panes?) -> Unit,
    /** What a single pane shows. */
    listFirst: Boolean = false,
    /** Whether these panes are used, or a single one all the same. */
    use: (RecordingPanes.Panes) -> Boolean = { true },
    content: @Composable (RecordingPanes.Panes?) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val panes = RecordingPanes.of(rememberSettingsWindow(maxWidth.value))?.takeIf(use)
        // The space before the list has its color.
        Row(Modifier.fillMaxSize().then(if (panes?.shared == true) Modifier.background(Gt.colors.bgBody) else Modifier)) {
            val aloud = Modifier.semantics { isTraversalGroup = true }
            val whole = Modifier.weight(1f).fillMaxHeight()
            Box(when {
                panes != null -> Modifier.width(panes.list.dp).fillMaxHeight().padding(start = panes.start.dp)
                listFirst -> whole
                else -> Modifier.size(0.dp)
            }.then(aloud)) { if (panes != null || listFirst) list(panes) }
            Box((if (panes != null || !listFirst) whole else Modifier.size(0.dp)).then(aloud)) {
                if (panes != null || !listFirst) content(panes)
            }
        }
    }
}

/** Laid out [by] wider at both sides than the place it is given: brings content with wider margins of its own to the same line. Its backgrounds end where the place ends. */
internal fun Modifier.widened(by: Dp): Modifier = if (by.value == 0f) this else clipToBounds().layout { measurable, constraints ->
    val extra = by.roundToPx()
    val wide = constraints.maxWidth + extra * 2
    val placed = measurable.measure(constraints.copy(minWidth = wide, maxWidth = wide))
    layout(constraints.maxWidth, placed.height) { placed.place(-extra, 0) }
}

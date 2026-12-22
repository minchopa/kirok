package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.search.FindRules
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.tnum

/**
 * Widths of the find bar (M2.1 A). The count and the three buttons have fixed widths; the query field takes the rest
 * and never gets narrower than [MIN_FIELD_DP]: when the row cannot give it that much (split screen, 320dp phones) the
 * field gets its own row above the controls.
 */
object FindBarLayout {
    const val PADDING_DP = 8
    const val SPACING_DP = 4
    const val COUNT_DP = 60
    const val BUTTON_DP = 48
    const val MIN_FIELD_DP = 120

    /** Width of count + ‹ + › + 닫기 with the gaps between them and the field. */
    const val CONTROLS_DP = COUNT_DP + 3 * BUTTON_DP + 4 * SPACING_DP

    fun twoRows(widthDp: Int): Boolean = widthDp - 2 * PADDING_DP - CONTROLS_DP < MIN_FIELD_DP

    /** Width the query field gets at [widthDp]. */
    fun fieldWidthDp(widthDp: Int): Int =
        if (twoRows(widthDp)) widthDp - 2 * PADDING_DP else widthDp - 2 * PADDING_DP - CONTROLS_DP
}

/** In-transcript find bar: query, `3/12` position, non-wrapping previous/next and close. */
@Composable
fun FindBar(
    query: String,
    onQueryChange: (String) -> Unit,
    total: Int,
    index: Int?,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** Set by the magnifier only: opening from a search result must not raise the keyboard. */
    requestFocus: Boolean = false,
    onFocusRequested: () -> Unit = {},
    onShown: (Boolean) -> Unit = {},
) {
    DisposableEffect(Unit) { onShown(true); onDispose { onShown(false) } }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val prev = FindRules.prevIndex(index, total)
    val next = FindRules.nextIndex(index, total)
    BoxWithConstraints(
        modifier.fillMaxWidth().background(Gt.colors.bgSurface).padding(horizontal = FindBarLayout.PADDING_DP.dp, vertical = 4.dp),
    ) {
        val twoRows = FindBarLayout.twoRows(maxWidth.value.toInt() + 2 * FindBarLayout.PADDING_DP)
        val field: @Composable (Modifier) -> Unit = { m ->
            // Started together with the field, which is composed during layout: before that there is nothing to focus.
            LaunchedEffect(requestFocus) {
                if (requestFocus) {
                    withFrameNanos { }
                    focus.requestFocus()
                    keyboard?.show()
                    onFocusRequested()
                }
            }
            OutlinedTextField(
                query, onQueryChange, m.widthIn(min = FindBarLayout.MIN_FIELD_DP.dp).focusRequester(focus),
                singleLine = true,
                placeholder = { Text("찾기", maxLines = 1) },
                textStyle = MaterialTheme.typography.bodyMedium,
            )
        }
        val controls: @Composable () -> Unit = {
            Text(
                if (total <= 0) "0/0" else "${(index ?: 0) + 1}/$total",
                style = Gt.type.caption.tnum(), color = Gt.colors.textSecondary,
                maxLines = 1, softWrap = false, textAlign = TextAlign.Center,
                modifier = Modifier.width(FindBarLayout.COUNT_DP.dp),
            )
            IconButton(
                onClick = { prev?.let { onPrev() } }, enabled = prev != null,
                modifier = Modifier.size(FindBarLayout.BUTTON_DP.dp).semantics { contentDescription = "이전 일치" },
            ) { Text("‹", style = MaterialTheme.typography.titleLarge) }
            IconButton(
                onClick = { next?.let { onNext() } }, enabled = next != null,
                modifier = Modifier.size(FindBarLayout.BUTTON_DP.dp).semantics { contentDescription = "다음 일치" },
            ) { Text("›", style = MaterialTheme.typography.titleLarge) }
            IconButton(onClick = onClose, modifier = Modifier.size(FindBarLayout.BUTTON_DP.dp)) {
                Text("닫기", style = MaterialTheme.typography.labelLarge, color = Gt.colors.textAccent, maxLines = 1, softWrap = false)
            }
        }
        if (twoRows) {
            Column {
                field(Modifier.fillMaxWidth())
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FindBarLayout.SPACING_DP.dp, Alignment.End),
                ) { controls() }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FindBarLayout.SPACING_DP.dp),
            ) {
                field(Modifier.weight(1f))
                controls()
            }
        }
    }
}

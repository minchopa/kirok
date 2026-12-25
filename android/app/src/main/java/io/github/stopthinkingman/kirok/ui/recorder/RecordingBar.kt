package io.github.stopthinkingman.kirok.ui.recorder

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.recorder.RecorderService
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.theme.grouped

/** The state and time of the running recorder, below another recording. A tap leads back to the recorder. */
@Composable
internal fun RecordingBar(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val c = Gt.colors
    val ui by RecorderService.state.collectAsState()
    val pill = RecorderUiRules.pill(ui.status) ?: return
    Row(
        Modifier.fillMaxWidth().background(c.bgSurface).clickable(role = Role.Button, onClickLabel = "녹음 화면으로 돌아가기", onClick = onOpen).then(modifier)
            .heightIn(min = 56.dp).padding(horizontal = GtSpace.lg, vertical = GtSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(toneColor(pill.tone, c.textSecondary)))
        Text(pill.label, Modifier.padding(start = GtSpace.md), style = Gt.type.supporting, color = c.textPrimary)
        // The time changes ten times a second: not for a screen reader.
        Text(RecorderUiRules.timer(ui.positionMs), Modifier.weight(1f).padding(horizontal = GtSpace.md).clearAndSetSemantics { }, style = Gt.type.supporting, color = c.textSecondary)
        Text("녹음 화면으로", style = Gt.type.supporting, color = c.grouped.link)
    }
}

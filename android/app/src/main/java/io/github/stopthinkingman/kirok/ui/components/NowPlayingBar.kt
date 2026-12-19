package io.github.stopthinkingman.kirok.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.playback.NowPlaying
import io.github.stopthinkingman.kirok.playback.PlaybackRules
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.theme.semibold

/**
 * In-app "now playing" strip shown above the navigation bar on every screen except the playing
 * recording's own detail (which has the full player) and the recorder.
 * Thin progress line · moving level bars · title/subtitle · play/pause · close. Tap opens the recording.
 */
@Composable
fun NowPlayingBar(
    now: NowPlaying,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Gt.colors
    Column(modifier.fillMaxWidth().background(c.bgSurface)) {
        // Progress (not seekable here; the detail screen has the full seek bar).
        Box(Modifier.fillMaxWidth().height(2.dp).background(c.bgMuted)) {
            Box(Modifier.fillMaxWidth(PlaybackRules.progress(now.positionMs, now.durationMs)).fillMaxHeight().background(c.accent))
        }
        Row(
            Modifier.fillMaxWidth().height(60.dp)
                .clickable(role = Role.Button, onClick = onOpen)
                .semantics { contentDescription = "재생 중: ${now.title}" }
                .padding(start = GtSpace.lg, end = GtSpace.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(40.dp).clip(GtShapes.element).background(c.accentMuted),
                contentAlignment = Alignment.Center,
            ) { LevelBars(now.playing) }
            Column(Modifier.weight(1f).padding(horizontal = GtSpace.md)) {
                Text(now.title, style = Gt.type.supporting.semibold(), color = c.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (now.subtitle.isNotBlank()) {
                    Text(now.subtitle, style = Gt.type.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Box(
                Modifier.size(GtSpace.touch).clip(GtShapes.full).clickable(role = Role.Button, onClick = onToggle)
                    .semantics { contentDescription = if (now.playing) "일시정지" else "재생" },
                contentAlignment = Alignment.Center,
            ) { GtIcon(if (now.playing) GtIcons.pause else GtIcons.play, null, tint = c.textPrimary, size = 28.dp) }
            Box(
                Modifier.size(GtSpace.touch).clip(GtShapes.full).clickable(role = Role.Button, onClick = onClose)
                    .semantics { contentDescription = "재생 닫기" },
                contentAlignment = Alignment.Center,
            ) { GtIcon(GtIcons.close, null, tint = c.textSecondary, size = 22.dp) }
        }
    }
}

/** Four level bars that bounce while playing and rest when paused. */
@Composable
private fun LevelBars(playing: Boolean) {
    val c = Gt.colors
    val transition = rememberInfiniteTransition(label = "levels")
    val rest = listOf(0.45f, 0.8f, 0.6f, 0.35f)
    val periods = listOf(520, 380, 460, 600)
    Row(Modifier.height(18.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
        rest.forEachIndexed { i, r ->
            val moving by transition.animateFloat(
                initialValue = 0.25f, targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(periods[i], easing = LinearEasing), RepeatMode.Reverse),
                label = "bar$i",
            )
            val h = if (playing) moving else r
            Box(Modifier.width(3.dp).fillMaxHeight(h).clip(GtShapes.full).background(c.accent))
        }
    }
}

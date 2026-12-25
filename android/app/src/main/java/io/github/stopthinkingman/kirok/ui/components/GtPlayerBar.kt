@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package io.github.stopthinkingman.kirok.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.theme.tnum

val PLAYBACK_SPEEDS = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)

/** 1.0x · 1.25x · 1.5x · 2.0x · 0.75x */
fun speedLabel(s: Float): String = "${Math.round(s * 100) / 100.0}x"

/** Where the parts of the player go, by width (dp) and font: the speed is never cut. */
object PlayerBarRules {
    /** [oneRow]: time, buttons and speed side by side. Otherwise the time is above, with the speed when [speedAbove]. */
    data class Layout(val oneRow: Boolean, val side: Int, val speedAbove: Boolean)

    private const val PADDING = 32
    /** Back, play, forward. */
    private const val BUTTONS = 48 + 68 + 48
    private const val MARK = 48

    fun layout(widthDp: Float, fontScale: Float, time: String, speed: String, mark: Boolean, moments: Boolean): Layout {
        // Digits of 12 sp are 7 dp wide, of 14 sp 8.5 dp; the chip has 14 dp on both sides.
        val chip = 28 + speed.length * 8.5f * fontScale
        // The same room on both sides keeps the play button in the middle.
        val side = maxOf(96f, time.length * 7f * fontScale, chip)
        val buttons = BUTTONS + (if (mark) MARK else 0)
        val count = if (moments) maxOf(48f, 8 + 40 * fontScale) else 0f
        return Layout(
            oneRow = widthDp >= PADDING + buttons + 2 * side + count, side = kotlin.math.ceil(side).toInt(),
            speedAbove = widthDp - PADDING - buttons < chip,
        )
    }
}

/**
 * Bottom-pinned player: draggable seek bar + current/total time + 10 s back · play/pause · 10 s forward · speed.
 * Pure UI; playback lives in the app-wide media session.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GtPlayerBar(
    positionMs: Long,
    durationMs: Long,
    playing: Boolean,
    speed: Float,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onSkip: (Long) -> Unit,
    onSpeed: () -> Unit,
    modifier: Modifier = Modifier,
    /** v3 (§6.3): bookmark positions drawn as dots above the seek bar; tap a dot to jump. */
    marks: List<Long> = emptyList(),
    onMark: (() -> Unit)? = null,
    onMarkLong: (() -> Unit)? = null,
    momentCount: Int = 0,
    onMoments: (() -> Unit)? = null,
) {
    val c = Gt.colors
    var dragging by remember { mutableStateOf<Float?>(null) }
    val total = durationMs.coerceAtLeast(1)
    val fraction = dragging ?: (positionMs.toFloat() / total).coerceIn(0f, 1f)
    val momentsAction = onMoments?.takeIf { momentCount > 0 }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val shown = dragging?.let { (it * total).toLong() } ?: positionMs
        val time = "${TranscriptFormatter.timestamp(shown)} / ${TranscriptFormatter.timestamp(durationMs)}"
        val layout = PlayerBarRules.layout(maxWidth.value, LocalDensity.current.fontScale, time, speedLabel(speed), onMark != null, momentsAction != null)
        val compact = !layout.oneRow
        Column(
            Modifier.fillMaxWidth().shadow(8.dp).background(c.bgSurface).navigationBarsPadding()
                .padding(horizontal = GtSpace.lg).padding(top = 2.dp, bottom = GtSpace.sm),
        ) {
            // The mark-dot line always stays independent and exactly as wide as the slider below it.
            if (marks.isNotEmpty()) MarksDots(marks, total, onSeek, Modifier.fillMaxWidth().height(10.dp))
            Slider(
                value = fraction,
                onValueChange = { dragging = it },
                onValueChangeFinished = { dragging?.let { onSeek((it * total).toLong()) }; dragging = null },
                modifier = Modifier.fillMaxWidth().height(28.dp).semantics { contentDescription = "재생 위치" },
                colors = SliderDefaults.colors(
                    thumbColor = c.accent, activeTrackColor = c.accent, inactiveTrackColor = c.bgMuted,
                ),
                thumb = { Box(Modifier.size(14.dp).clip(GtShapes.full).background(c.accent)) },
                track = { st ->
                    SliderDefaults.Track(
                        sliderState = st, modifier = Modifier.height(4.dp),
                        colors = SliderDefaults.colors(activeTrackColor = c.accent, inactiveTrackColor = c.borderEmphasized),
                        thumbTrackGapSize = 0.dp, drawStopIndicator = null,
                    )
                },
            )
            Column {
                // The time in one piece: the count and the speed go below it where they do not fit beside it.
                if (compact) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(time, Modifier.align(Alignment.CenterVertically), style = Gt.type.caption.tnum(), color = c.textSecondary, maxLines = 1, softWrap = false)
                    Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically) {
                        momentsAction?.let { MomentCountButton(momentCount, it) }
                        if (layout.speedAbove) GtChip(speedLabel(speed), selected = speed != 1f, onClick = onSpeed)
                    }
                }
                Row(Modifier.fillMaxWidth(), Arrangement.Center, Alignment.CenterVertically) {
                    if (!compact) Text(
                        time,
                        style = Gt.type.caption.tnum(), color = c.textSecondary, modifier = Modifier.width(layout.side.dp), maxLines = 1,
                    )
                    if (!compact) Spacer(Modifier.weight(1f))
                    SkipButton(back = true) { onSkip(-10_000) }
                    Box(
                        Modifier.padding(horizontal = GtSpace.sm).size(52.dp).clip(GtShapes.full).background(c.accent)
                            .clickable(role = Role.Button, onClick = onTogglePlay)
                            .semantics { contentDescription = if (playing) "일시정지" else "재생" },
                        contentAlignment = Alignment.Center,
                    ) { GtIcon(if (playing) GtIcons.pause else GtIcons.play, null, tint = c.onAccent, size = 30.dp) }
                    SkipButton(back = false) { onSkip(10_000) }
                    if (onMark != null) Box(
                        Modifier.size(GtSpace.touch).clip(GtShapes.full)
                            .combinedClickable(onClick = onMark, onLongClick = onMarkLong)
                            .semantics { contentDescription = "현재 위치 표시 (길게: 메모·사진)" },
                        contentAlignment = Alignment.Center,
                    ) { Text("⚑", color = c.textPrimary) }
                    if (!compact) momentsAction?.let { MomentCountButton(momentCount, it) }
                    if (!compact) Spacer(Modifier.weight(1f))
                    if (!compact || !layout.speedAbove) Box(if (compact) Modifier.weight(1f) else Modifier.width(layout.side.dp), contentAlignment = Alignment.CenterEnd) {
                        GtChip(speedLabel(speed), selected = speed != 1f, onClick = onSpeed)
                    }
                }
            }
        }
    }
}

@Composable
private fun MarksDots(marks: List<Long>, total: Long, onSeek: (Long) -> Unit, modifier: Modifier) {
    val c = Gt.colors
    BoxWithConstraints(modifier) {
        val w = maxWidth
        marks.forEach { m ->
            val x = w * (m.toFloat() / total).coerceIn(0f, 1f)
            Box(
                Modifier.offset(x = x - 4.dp).size(8.dp).clip(GtShapes.full).background(c.warning)
                    .clickable { onSeek(m) }.semantics { contentDescription = "표시 ${TranscriptFormatter.timestamp(m)}" },
            )
        }
    }
}

@Composable
private fun MomentCountButton(count: Int, onClick: () -> Unit) {
    val c = Gt.colors
    Box(
        Modifier.height(GtSpace.touch).widthIn(min = GtSpace.touch).clip(GtShapes.full)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "표시 ${count}개 모아보기" }
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) { Text("표시 $count", style = Gt.type.caption, color = c.textPrimary, maxLines = 1) }
}

@Composable
private fun SkipButton(back: Boolean, onClick: () -> Unit) {
    val c = Gt.colors
    Box(
        Modifier.size(GtSpace.touch).clip(GtShapes.full).clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (back) "10초 뒤로" else "10초 앞으로" },
        contentAlignment = Alignment.Center,
    ) {
        GtIcon(GtIcons.replay, null, tint = c.textPrimary, size = 30.dp, modifier = if (back) Modifier else Modifier.scale(scaleX = -1f, scaleY = 1f))
        Text("10", style = Gt.type.caption.copy(fontSize = 9.sp).tnum(), color = c.textPrimary, modifier = Modifier.offset(y = 1.dp))
    }
}

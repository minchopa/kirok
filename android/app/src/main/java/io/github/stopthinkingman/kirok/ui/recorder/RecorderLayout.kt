package io.github.stopthinkingman.kirok.ui.recorder

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stopthinkingman.kirok.recorder.RecorderService
import io.github.stopthinkingman.kirok.recorder.RecorderService.Status
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.grouped
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Voice Memos style palette (iOS system colors); the screen follows the app's light/dark mode. */
private object MemoColors {
    val red = Color(0xFFFF3B30)
    val orange = Color(0xFFFF9500)
}

internal fun toneColor(tone: RecorderUiRules.Tone, muted: Color) = when (tone) {
    RecorderUiRules.Tone.RED -> MemoColors.red
    RecorderUiRules.Tone.ORANGE -> MemoColors.orange
    RecorderUiRules.Tone.GRAY -> muted
}

/**
 * Voice Memos style recorder: `< 닫기` · 새 녹음 · status pill on top, a live red waveform with a center playhead,
 * a large tabular timer with one secondary line, and a rounded control dock (pause · record/stop · 완료).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecorderLayout(
    ui: RecorderService.Ui,
    bars: List<Float>,
    autoTranscribe: Boolean,
    momentCount: Int,
    recentMoment: String? = null,
    problem: String?,
    snackbar: SnackbarHostState,
    onClose: () -> Unit,
    onCenter: () -> Unit,
    onPauseResume: () -> Unit,
    onTrailing: () -> Unit,
    onMark: () -> Unit,
    onNote: () -> Unit,
    onPhoto: () -> Unit,
    onMoments: () -> Unit,
) {
    val c = Gt.colors
    val g = c.grouped
    val dark = c.isDark
    val page = if (dark) Color.Black else Color(0xFFF2F2F7)
    val dock = if (dark) Color(0xFF1C1C1E) else Color.White
    val ink = if (dark) Color(0xFFFAFAFA) else Color(0xFF151518)
    val muted = if (dark) Color(0xFFAAAAB1) else Color(0xFF686870)

    // Date line: start of this session (now minus elapsed), fixed once recording begins.
    val startMs = remember(ui.sessionId) { System.currentTimeMillis() - ui.positionMs }
    val date = remember(ui.sessionId, ui.status == Status.IDLE) {
        val pattern = if (ui.status == Status.IDLE) "M월 d일 (E)" else "M월 d일 a h:mm"
        SimpleDateFormat(pattern, Locale.KOREAN).format(Date(if (ui.status == Status.IDLE) System.currentTimeMillis() else startMs))
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(page)) {
        // A split window or a phone on its side: a smaller dock and wave, and what still does not fit scrolls.
        val low = maxHeight < 560.dp
        Column(Modifier.fillMaxSize()) {
            TopBar(ui.status, ink, muted, onClose)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val room = maxHeight
            // Hardly room for the text: the wave gives way, and the buttons for marks come before the line about the date.
            val small = room / LocalDensity.current.fontScale < 240.dp
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = room),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceEvenly,
            ) {
                Waveform(bars, ui.status, ink, Modifier.fillMaxWidth().height(if (room >= 440.dp) 220.dp else if (small) (room * 0.25f).coerceAtLeast(40.dp) else room * 0.45f))
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 20.dp)) {
                    Text(
                        RecorderUiRules.timer(ui.positionMs),
                        style = TextStyle(fontSize = 48.sp, lineHeight = 53.sp, fontWeight = FontWeight.Normal, fontFeatureSettings = "tnum", letterSpacing = (-1.5).sp),
                        color = ink,
                        modifier = Modifier.semantics { contentDescription = "녹음 시간 ${RecorderUiRules.timer(ui.positionMs)}" },
                    )
                    val marks: @Composable () -> Unit = {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                            SmallAction("⚑ 표시", g.link, onMark)
                            SmallAction("메모", g.link, onNote)
                            SmallAction("사진", g.link, onPhoto)
                            if (momentCount > 0) SmallAction("표시 ${momentCount}개", g.link, onMoments)
                        }
                    }
                    if (small && RecorderUiRules.active(ui.status)) marks()
                    Spacer(Modifier.height(8.dp))
                    Text(
                        RecorderUiRules.subtitle(ui.status, date, autoTranscribe),
                        style = TextStyle(fontSize = 15.sp, lineHeight = 20.sp), color = muted, textAlign = TextAlign.Center,
                    )
                    problem?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, style = TextStyle(fontSize = 14.sp, lineHeight = 19.sp), color = MemoColors.red, textAlign = TextAlign.Center)
                    }
                    if (RecorderUiRules.active(ui.status)) {
                        if (!small) { Spacer(Modifier.height(14.dp)); marks() }
                        recentMoment?.let { label ->
                            Spacer(Modifier.height(8.dp))
                            Box(
                                Modifier.heightIn(min = 44.dp).clip(CircleShape).background(g.link.copy(alpha = 0.12f))
                                    .clickable(role = Role.Button, onClick = onMoments)
                                    .semantics { contentDescription = "$label · 표시 목록 열기" }
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    label, style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = ink,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            }
            Dock(ui.status, low, dock, page, ink, g.link, onPauseResume, onCenter, onTrailing)
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = if (low) 116.dp else 180.dp))
    }
}

@Composable
private fun TopBar(status: Status, ink: Color, muted: Color, onClose: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 8.dp)) {
        // Where the three do not fit beside each other, the state goes before the title and the word on the button.
        val room = maxWidth / LocalDensity.current.fontScale
        Row(
            Modifier.align(Alignment.CenterStart).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onClose)
                .then(if (room < CLOSE_WORD_DP.dp) Modifier.semantics { contentDescription = "닫기" } else Modifier)
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GtIcon(GtIcons.chevronLeft, null, tint = muted, size = 30.dp)
            if (room >= CLOSE_WORD_DP.dp) Text("닫기", style = TextStyle(fontSize = 17.sp), color = muted)
        }
        if (room >= TITLE_DP.dp) Text("새 녹음", Modifier.align(Alignment.Center), style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold), color = ink)
        RecorderUiRules.pill(status)?.let { p ->
            val tone = toneColor(p.tone, muted)
            Row(
                Modifier.align(Alignment.CenterEnd).padding(start = 40.dp, end = 8.dp).clip(CircleShape).background(tone.copy(alpha = 0.14f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(tone))
                Spacer(Modifier.size(6.dp))
                Text(p.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = tone)
            }
        }
    }
}

private const val CLOSE_WORD_DP = 210
private const val TITLE_DP = 270

/** Bars scroll left from the red playhead (newest at the center); the right half is the not-yet-recorded baseline. */
@Composable
private fun Waveform(bars: List<Float>, status: Status, ink: Color, modifier: Modifier) {
    val red = MemoColors.red
    val live = status == Status.RECORDING || status == Status.PAUSED
    Canvas(modifier.semantics { contentDescription = "음성 파형" }) {
        val step = 5.dp.toPx()
        val stroke = 2.5.dp.toPx()
        val mid = size.height / 2
        val half = mid - 12.dp.toPx()
        val cx = size.width / 2
        val slots = (cx / step).toInt()
        // Recorded bars, newest next to the playhead, fading out toward the edge.
        val shown = bars.takeLast(slots)
        shown.forEachIndexed { i, f ->
            val fromCenter = shown.size - i
            val x = cx - fromCenter * step
            val h = (f * half).coerceAtLeast(1.dp.toPx())
            val fade = (1f - fromCenter / slots.toFloat() * 0.6f).coerceIn(0.25f, 1f)
            drawLine(red.copy(alpha = 0.72f * fade), Offset(x, mid - h), Offset(x, mid + h), stroke, StrokeCap.Round)
        }
        // Baseline ticks where nothing is recorded yet.
        val tick = 1.dp.toPx()
        for (k in 1..slots) {
            val xr = cx + k * step
            drawLine(ink.copy(alpha = 0.18f), Offset(xr, mid - tick), Offset(xr, mid + tick), stroke, StrokeCap.Round)
            if (k > shown.size) {
                val xl = cx - k * step
                drawLine(ink.copy(alpha = 0.18f), Offset(xl, mid - tick), Offset(xl, mid + tick), stroke, StrokeCap.Round)
            }
        }
        // Playhead: 2 dp red line with dots at both ends.
        val top = 4.dp.toPx()
        val bottom = size.height - 4.dp.toPx()
        drawLine(red.copy(alpha = if (live) 1f else 0.6f), Offset(cx, top), Offset(cx, bottom), 2.dp.toPx())
        drawCircle(red, 3.dp.toPx(), Offset(cx, top))
        drawCircle(red, 3.dp.toPx(), Offset(cx, bottom))
    }
}

@Composable
private fun SmallAction(label: String, color: Color, onClick: () -> Unit) {
    Text(
        label,
        Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp),
        style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium), color = color,
    )
}

/** Rounded control dock: left pause/resume (52 dp), center record/stop (88 dp ring), right 완료/취소. */
@Composable
private fun Dock(
    status: Status, low: Boolean, dock: Color, page: Color, ink: Color, link: Color,
    onPauseResume: () -> Unit, onCenter: () -> Unit, onTrailing: () -> Unit,
) {
    val center = RecorderUiRules.center(status)
    val active = RecorderUiRules.active(status)
    val paused = status == Status.PAUSED
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(dock)
            .navigationBarsPadding().padding(horizontal = if (low) 8.dp else 20.dp).padding(top = if (low) 10.dp else 36.dp, bottom = if (low) 10.dp else 42.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(Modifier.widthIn(max = 520.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(52.dp).alpha(if (active) 1f else 0.36f).clip(CircleShape).background(page)
                        .clickable(enabled = active, role = Role.Button, onClick = onPauseResume)
                        .semantics { contentDescription = if (paused) "재개" else "일시정지" },
                    contentAlignment = Alignment.Center,
                ) { GtIcon(if (paused) GtIcons.play else GtIcons.pause, null, tint = ink, size = 24.dp) }
            }
            RecordButton(center, onCenter)
            Box(Modifier.weight(1f).heightIn(min = 52.dp), contentAlignment = Alignment.Center) {
                RecorderUiRules.trailing(status)?.let { label ->
                    // Two syllables in what is left beside the round button: the font stops growing before they break.
                    BoxWithConstraints {
                        val side = if (maxWidth < 90.dp) 4.dp else 14.dp
                        val fit = with(LocalDensity.current) { minOf(18.sp.toPx(), (maxWidth - side * 2).toPx() / 2.1f).toSp() }
                        Text(
                            label,
                            Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onTrailing)
                                .padding(horizontal = side, vertical = 13.dp),
                            style = TextStyle(fontSize = fit, fontWeight = FontWeight.SemiBold), color = link, maxLines = 1, softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordButton(center: RecorderUiRules.Center, onClick: () -> Unit) {
    val stop = center == RecorderUiRules.Center.STOP
    val busy = center == RecorderUiRules.Center.BUSY
    val inner by animateDpAsState(if (stop) 36.dp else 70.dp, label = "record-inner")
    val radius by animateDpAsState(if (stop) 9.dp else 35.dp, label = "record-radius")
    Box(
        Modifier.size(88.dp).alpha(if (busy) 0.36f else 1f).clip(CircleShape).border(4.dp, MemoColors.red, CircleShape)
            .clickable(enabled = !busy, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = if (stop) "녹음 종료" else "녹음 시작"
                if (busy) stateDescription = "처리 중"
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(inner).clip(RoundedCornerShape(radius)).background(MemoColors.red))
    }
}

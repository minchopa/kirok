@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stopthinkingman.kirok.data.correct.CorrectRules
import io.github.stopthinkingman.kirok.data.db.CorrectionGuessEntity
import io.github.stopthinkingman.kirok.data.guess.GuessRules
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons

/** The `원문 / 추측 보정 N / 정리본` chips; the guess chip is hidden when nothing is pending. */
@Composable
internal fun TranscriptViewChips(
    selected: Int,
    guessCount: Int,
    onOriginal: () -> Unit,
    onGuess: () -> Unit,
    onPolish: (() -> Unit)?,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    // M2.1 E: the chip row scrolls sideways instead of squeezing a chip until its label wraps per syllable.
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected == 0, onOriginal, { ChipLabel("원문") })
        // Always there (M3): with 0 guesses it is where "AI 보정(추측) 받기" lives.
        FilterChip(selected == 1, onGuess, { ChipLabel("추측 보정 $guessCount") })
        if (onPolish != null) FilterChip(selected == 2, onPolish, { ChipLabel("정리본") })
        trailing()
    }
}

/** One-line chip label (never wraps). */
@Composable
internal fun ChipLabel(text: String) = Text(text, maxLines = 1, softWrap = false)

/**
 * 추측 보정 review (M2). Shows the utterances that have visible guesses, as they read now, with every guessed span
 * marked by a dotted underline, a light background and a small `추측` tag (never by color alone). Nothing changes the
 * transcript until [onAccept].
 */
@Composable
internal fun GuessView(
    eff: List<EffectiveUtterance>,
    guesses: List<CorrectionGuessEntity>,
    aliases: Map<String, String>,
    timed: Boolean,
    onAccept: (List<Long>) -> Unit,
    onReject: (List<Long>) -> Unit,
    onSeek: (Long) -> Unit,
    back: () -> Unit,
    onPolish: (() -> Unit)?,
    correct: CorrectRules.Button = CorrectRules.Button.Hidden,
    onCorrect: () -> Unit = {},
    onCancelCorrect: () -> Unit = {},
) {
    val colors = Gt.colors
    val byWs = remember(guesses) { guesses.groupBy { it.wordStart } }
    val rows = remember(eff, byWs) { eff.filter { it.wordStart in byWs } }
    var open by remember { mutableStateOf<Pair<EffectiveUtterance, CorrectionGuessEntity>?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    open?.let { (u, g) ->
        GtBottomSheet({ open = null }, "추측 보정") {
            Text("${g.fromText}  →  ${g.toText}", style = MaterialTheme.typography.titleMedium)
            Text("출처: ${GuessRules.sourceLabel(g.source)} · 틀릴 수 있어요", style = MaterialTheme.typography.bodySmall)
            if (g.source == GuessRules.SOURCE_AI && !g.reason.isNullOrBlank()) Text("이유: ${g.reason}", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ onAccept(listOf(g.id)); open = null }) { Text("추측 수락") }
                OutlinedButton({ onReject(listOf(g.id)); open = null }) { Text("추측 거절") }
            }
            if (timed) TextButton({ onSeek(u.startMs) }) { Text("이 부분 듣기") }
        }
    }
    if (confirmAll) {
        GtConfirmDialog(
            "추측 보정 모두 수락", "${guesses.size}곳을 바꿉니다. 원문은 보존되고 발화마다 되돌릴 수 있어요.", "모두 수락",
            { onAccept(guesses.map { it.id }); confirmAll = false }, { confirmAll = false },
            icon = GtIcons.info, destructive = false,
        )
    }
    val speakers = remember(eff) { EffectiveTranscript.speakers(eff) }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                TranscriptViewChips(1, guesses.size, back, {}, onPolish)
                Text(
                    GuessRules.notice(guesses.map { it.source }.toSet()),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().background(colors.infoMuted).padding(8.dp),
                )
                CorrectButtonRow(correct, onCorrect, onCancelCorrect)
                if (guesses.isEmpty()) Text("검토할 추측이 없습니다.", Modifier.padding(top = 8.dp))
            }
            items(rows, key = { it.wordStart }) { u ->
                val list = byWs[u.wordStart].orEmpty()
                val spans = remember(u.text, list) { displaySpans(u.text, list) }
                Column {
                    if (u.wordStart != EffectiveTranscript.WHOLE) Text(
                        (u.speaker?.let { SpeakerLabels.display(it, aliases) } ?: "") + "  " + TranscriptFormatter.timestamp(u.startMs),
                        color = u.speaker?.let { colors.speaker(speakers.indexOf(it).coerceAtLeast(0)) } ?: MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    val marked = colors.accentMuted
                    val line = colors.accent
                    val tagColor = colors.textAccent
                    val text = remember(spans, marked, tagColor) {
                        buildAnnotatedString {
                            var pos = 0
                            for (s in spans.parts) {
                                if (s.start > pos) append(u.text.substring(pos, s.start))
                                withStyle(SpanStyle(background = marked)) { append(u.text.substring(s.start, s.end)) }
                                withStyle(SpanStyle(fontSize = 10.sp, color = tagColor, fontWeight = FontWeight.Bold)) { append(tagOf(s.guess)) }
                                pos = s.end
                            }
                            if (pos < u.text.length) append(u.text.substring(pos))
                        }
                    }
                    var layout by remember(u.wordStart) { mutableStateOf<TextLayoutResult?>(null) }
                    Text(
                        text, style = MaterialTheme.typography.bodyLarge, onTextLayout = { layout = it },
                        modifier = Modifier.fillMaxWidth()
                            .drawBehind {
                                val l = layout ?: return@drawBehind
                                val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                                for (s in spans.parts) {
                                    val a = s.displayStart
                                    val b = s.displayEnd
                                    if (b <= a || b > l.layoutInput.text.length) continue
                                    val first = l.getLineForOffset(a)
                                    val last = l.getLineForOffset(b - 1)
                                    for (ln in first..last) {
                                        val x0 = if (ln == first) l.getHorizontalPosition(a, true) else l.getLineLeft(ln)
                                        val x1 = if (ln == last) l.getHorizontalPosition(b, true) else l.getLineRight(ln)
                                        val y = l.getLineBottom(ln) - 1.dp.toPx()
                                        drawLine(line, Offset(minOf(x0, x1), y), Offset(maxOf(x0, x1), y), 1.5.dp.toPx(), pathEffect = dash)
                                    }
                                }
                            }
                            .pointerInput(spans) {
                                detectTapGestures { p ->
                                    val off = layout?.getOffsetForPosition(p) ?: return@detectTapGestures
                                    spans.parts.firstOrNull { off >= it.displayStart && off < it.displayEnd + tagOf(it.guess).length }
                                        ?.let { open = u to it.guess }
                                }
                            },
                    )
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
        if (guesses.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ confirmAll = true }, Modifier.weight(1f)) { Text("추측 모두 수락 (${guesses.size})") }
            OutlinedButton({ onReject(guesses.map { it.id }) }, Modifier.weight(1f)) { Text("추측 모두 거절") }
        }
    }
}

private const val TAG = " 추측"
private const val AI_TAG = " AI 추측"

/** Inline tag after a guessed span: every variant says 추측 (rule 10); AI guesses say so. */
private fun tagOf(g: CorrectionGuessEntity) = if (g.source == GuessRules.SOURCE_AI) AI_TAG else TAG

/** "AI 보정(추측) 받기" (M3): the only place that starts a run. Hidden without a transcript. */
@Composable
private fun CorrectButtonRow(state: CorrectRules.Button, onCorrect: () -> Unit, onCancel: () -> Unit) {
    when (state) {
        CorrectRules.Button.Hidden -> Unit
        CorrectRules.Button.Ready -> Column(Modifier.padding(top = 8.dp)) {
            Text("PC 구독 AI가 잘못 들린 곳의 후보를 추측으로 올립니다. 확인하고 수락한 것만 반영됩니다.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onCorrect) { Text(CorrectRules.BUTTON) }
        }
        is CorrectRules.Button.Disabled -> Column(Modifier.padding(top = 8.dp)) {
            OutlinedButton({}, enabled = false) { Text(CorrectRules.BUTTON) }
            Text(state.why, style = MaterialTheme.typography.bodySmall)
        }
        is CorrectRules.Button.Running -> Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(state.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onCancel) { Text("취소") }
        }
    }
}

private class DisplaySpan(val start: Int, val end: Int, val displayStart: Int, val displayEnd: Int, val guess: CorrectionGuessEntity)
private class DisplaySpans(val parts: List<DisplaySpan>)

/** Where each guess sits in [text] and in the displayed string (which has a `추측` tag after every span). */
private fun displaySpans(text: String, guesses: List<CorrectionGuessEntity>): DisplaySpans {
    val located = guesses.mapNotNull { g -> GuessRules.locate(text, g.fromText, g.nth)?.let { g to it } }
        .sortedBy { it.second.start }
    val parts = mutableListOf<DisplaySpan>()
    var shift = 0
    var lastEnd = 0
    for ((g, s) in located) {
        if (s.start < lastEnd) continue // overlapping guesses: the first one is shown; the other comes back after a decision
        parts += DisplaySpan(s.start, s.endExclusive, s.start + shift, s.endExclusive + shift, g)
        shift += tagOf(g).length
        lastEnd = s.endExclusive
    }
    return DisplaySpans(parts)
}

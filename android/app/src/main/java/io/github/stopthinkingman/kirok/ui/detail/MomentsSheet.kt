@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.moments.MomentRules
import io.github.stopthinkingman.kirok.data.moments.MomentRules.Filter
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons

/** One moment row shared by [MomentsCard] and [MomentsSheet]. */
@Composable
fun MomentRow(
    m: MomentEntity,
    utterance: String?,
    highlighted: Boolean,
    onClick: () -> Unit,
    onPhoto: (String) -> Unit,
    onEdit: () -> Unit,
) {
    val kind = MomentRules.kind(m.text, m.photoPath)
    val line = MomentRules.firstLine(m.text, m.photoText) ?: if (kind == MomentRules.Kind.PHOTO) "사진" else "표시"
    Column(Modifier.fillMaxWidth().background(if (highlighted) Gt.colors.warningMuted else Color.Transparent).clickable(onClick = onClick).padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(TranscriptFormatter.timestamp(m.tMs), style = MaterialTheme.typography.labelMedium, color = Gt.colors.textSecondary)
            GtIcon(
                when (kind) {
                    MomentRules.Kind.PHOTO -> GtIcons.image
                    MomentRules.Kind.MEMO -> GtIcons.editNote
                    MomentRules.Kind.MARK -> GtIcons.pushPin
                },
                null, tint = Gt.colors.textSecondary, size = 18.dp,
            )
            Text(line, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!utterance.isNullOrBlank()) {
            Text(utterance, style = MaterialTheme.typography.bodySmall, color = Gt.colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 48.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            m.photoPath?.let { rel -> TextButton({ onPhoto(rel) }) { Text("사진 보기") } }
            TextButton({ onEdit() }) { Text("편집") }
        }
    }
}

/** Single edit sheet for a moment (opened from the card or the sheet; state lives in DetailScreen). */
@Composable
fun MomentEditSheet(m: MomentEntity, vm: DetailViewModel, close: () -> Unit) {
    var text by remember(m) { mutableStateOf(m.text.orEmpty()) }
    GtBottomSheet(close, "표시 · ${TranscriptFormatter.timestamp(m.tMs)}") {
        OutlinedTextField(text, { text = it.take(500) }, Modifier.fillMaxWidth(), label = { Text("메모") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ vm.setMomentText(m.id, text); close() }) { Text("저장") }
            TextButton({ vm.deleteMoment(m.id); close() }) { Text("삭제") }
        }
    }
}

/** Important moments navigation sheet: filters, utterance context, current-row highlight and fixed prev/next seek. */
@Composable
fun MomentsSheet(
    moments: List<MomentEntity>,
    utterances: List<EffectiveUtterance>,
    hasTimedTranscript: Boolean,
    positionMs: Long,
    onSeek: (Long) -> Unit,
    onPhoto: (String) -> Unit,
    onEdit: (MomentEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    var filter by remember { mutableStateOf(Filter.ALL) }
    val kinds = remember(moments) { moments.map { MomentRules.kind(it.text, it.photoPath) } }
    val counts = remember(kinds) { MomentRules.counts(kinds) }
    // If the selected filter becomes empty while the sheet is open, fall back to 전체.
    LaunchedEffect(counts, filter) {
        if (filter != Filter.ALL && (counts[filter] ?: 0) == 0) filter = Filter.ALL
    }
    val filtered = remember(moments, filter) {
        moments.filter { m ->
            filter == Filter.ALL || when (filter) {
                Filter.MARK -> MomentRules.kind(m.text, m.photoPath) == MomentRules.Kind.MARK
                Filter.MEMO -> MomentRules.kind(m.text, m.photoPath) == MomentRules.Kind.MEMO
                Filter.PHOTO -> MomentRules.kind(m.text, m.photoPath) == MomentRules.Kind.PHOTO
                Filter.ALL -> true
            }
        }
    }
    val times = remember(filtered) { filtered.map { it.tMs } }
    val starts = remember(utterances, hasTimedTranscript) { if (hasTimedTranscript) utterances.map { it.startMs } else emptyList() }
    // Binary-search results are cached per visible list, never recomputed for every row on each position tick.
    val utteranceByMoment = remember(filtered, starts, utterances) {
        if (starts.isEmpty()) emptyMap() else filtered.associate { m ->
            m.id to (MomentRules.utteranceIndexAt(starts, m.tMs)?.let { utterances.getOrNull(it)?.text }.orEmpty())
        }
    }
    val inferredIndex = remember(times, positionMs) { times.indexOfLast { it <= positionMs }.takeIf { it >= 0 } }
    // Explicit index keeps 0 ms duplicate timestamps individually reachable; a real position change resets it.
    var navIndex by remember(filter) { mutableStateOf<Int?>(null) }
    LaunchedEffect(positionMs) { navIndex = null }
    val activeIndex = navIndex?.takeIf { it in filtered.indices } ?: inferredIndex
    val prev = remember(times, positionMs, activeIndex) { MomentRules.prevIndex(times, positionMs, activeIndex) }
    val next = remember(times, positionMs, activeIndex) { MomentRules.nextIndex(times, positionMs, activeIndex) }
    GtBottomSheet(
        onDismiss, "중요한 순간",
        actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ prev?.let { navIndex = it; onSeek(times[it]) } }, Modifier.weight(1f), enabled = prev != null) { Text("‹ 이전") }
                OutlinedButton({ next?.let { navIndex = it; onSeek(times[it]) } }, Modifier.weight(1f), enabled = next != null) { Text("다음 ›") }
            }
        },
    ) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(Filter.ALL to "전체", Filter.MARK to "표시", Filter.MEMO to "메모", Filter.PHOTO to "사진").forEach { (f, label) ->
                val n = counts[f] ?: 0
                FilterChip(filter == f, { filter = f }, { Text("$label $n") }, enabled = n > 0)
            }
        }
        if (filtered.isEmpty()) Text("표시·메모가 없습니다", style = MaterialTheme.typography.bodySmall)
        Column(Modifier.fillMaxWidth()) {
            filtered.forEachIndexed { i, m ->
                MomentRow(
                    m, utteranceByMoment[m.id], highlighted = i == activeIndex,
                    onClick = { navIndex = i; onSeek(m.tMs) },
                    onPhoto = onPhoto, onEdit = { onEdit(m) },
                )
            }
        }
    }
}

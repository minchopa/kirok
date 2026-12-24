@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.theme.Gt

/** `[회의 ●] [핵심요약] [주간보고] [+]` (V3_PLAUD_PLAN.md §6.1). Long press: 대표로 지정 / 다시 만들기 / 삭제. */
@Composable
fun SummaryChipsRow(
    chips: List<SummaryChip>, selected: SummaryChip?, onSelect: (SummaryChip) -> Unit, onAdd: () -> Unit,
    onPrimary: (SummaryChip) -> Unit, onRegenerate: (SummaryChip) -> Unit, onDelete: (SummaryChip) -> Unit,
    wifiWaiting: Boolean = false,
) {
    var menuFor by remember { mutableStateOf<SummaryChip?>(null) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        chips.forEach { c ->
            val badge = when (c.row.state) {
                SummaryEntity.STATE_PENDING -> if (wifiWaiting) " · ${io.github.stopthinkingman.kirok.data.budget.WifiWait.LABEL}" else " · 대기"
                SummaryEntity.STATE_RUNNING -> " · 생성 중"
                SummaryEntity.STATE_FAILED -> " · 실패"
                else -> ""
            }
            FilterChip(
                selected = selected?.row?.id == c.row.id,
                onClick = { onSelect(c) },
                label = {
                    Text(
                        c.row.templateName + (if (c.row.isPrimary) " ●" else "") + badge,
                        modifier = Modifier.combinedClickable(onClick = { onSelect(c) }, onLongClick = { menuFor = c }),
                    )
                },
            )
        }
        AssistChip(onClick = onAdd, label = { Text("+ 요약 추가") })
    }
    menuFor?.let { c ->
        GtBottomSheet({ menuFor = null }, c.row.templateName) {
            c.row.stateReason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (!c.row.isPrimary && c.result != null) GtListRow("대표로 지정", subtitle = "홈 카드·검색·알림에 쓰입니다", onClick = { onPrimary(c); menuFor = null })
            GtListRow("다시 만들기", subtitle = "새 결과가 성공해야 교체됩니다", onClick = { onRegenerate(c); menuFor = null })
            GtListRow("삭제", titleColor = Gt.colors.textRed, onClick = { onDelete(c); menuFor = null })
        }
    }
}

/** Stale notices on the selected chip; never re-summarizes automatically (subscription usage). */
@Composable
fun SummaryStaleNotice(chip: SummaryChip?, momentCount: Int, job: io.github.stopthinkingman.kirok.data.db.DiarizeJobEntity?, onRegenerate: (SummaryChip) -> Unit) {
    chip ?: return
    val noSpeakers = SeparationRules.withoutSpeakers(chip.row.inputRev, chip.row.resultJson != null, SeparationRules.speakersRev(job))
    val lines = buildList {
        if (noSpeakers) add(SeparationRules.oldSummary(job))
        else if (chip.transcriptStale) add("교정 전 전사 기준")
        if (chip.notesStale) add("표시·메모 ${momentCount}개 중 일부가 요약에 반영되지 않았어요")
        if (chip.row.state == SummaryEntity.STATE_FAILED) add("다시 만들기 실패 · 이전 결과를 보여 줍니다")
    }
    if (lines.isEmpty()) return
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        TextButton({ onRegenerate(chip) }, Modifier.weight(1f, fill = false)) { Text(if (noSpeakers) SeparationRules.RESUMMARIZE else "다시 만들기") }
    }
}

/**
 * `▶ 03:12` (§6.5): plays from the first evidence utterance; long press lists all of them. Only the time is shown —
 * evidence is a navigation aid, not a guarantee, so the user listens and checks.
 */
@Composable
fun EvidenceChip(u: List<Int>, utterances: List<EffectiveUtterance>, onJump: (Long) -> Unit) {
    val targets = u.mapNotNull { n -> utterances.getOrNull(n) }
    if (targets.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    Text(
        "▶ " + TranscriptFormatter.timestamp(targets.first().startMs),
        color = Gt.colors.textAccent,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(start = 6.dp).combinedClickable(onClick = { onJump(targets.first().startMs) }, onLongClick = { open = true }),
    )
    if (open) GtBottomSheet({ open = false }, "근거 구간") {
        targets.forEach { t ->
            GtListRow(TranscriptFormatter.timestamp(t.startMs), onClick = { onJump(t.startMs); open = false })
        }
    }
}

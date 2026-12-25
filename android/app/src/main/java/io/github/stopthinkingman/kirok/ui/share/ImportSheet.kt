package io.github.stopthinkingman.kirok.ui.share

import androidx.compose.foundation.layout.*
import io.github.stopthinkingman.kirok.graph
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.imports.ImportBatch
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.ui.common.Format
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.namedByRow
import io.github.stopthinkingman.kirok.ui.theme.GtIcons

/**
 * I6 confirmation for explicit imports (share sheet and multi-file picker): names, length, cost, template,
 * then `전사 시작` / `목록에만 추가` / `취소`. Nothing is transcribed without this tap.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportConfirmSheet(
    batch: ImportBatch,
    onStart: (RecordingType) -> Unit,
    onListOnly: () -> Unit,
    onCancel: () -> Unit,
    onOpen: ((Long) -> Unit)? = null,
    /** v3.1: Wi-Fi only + mobile data now. */
    wifiWaiting: Boolean = false,
) {
    val settings by androidx.compose.ui.platform.LocalContext.current.graph.settings.settings.collectAsState(initial = io.github.stopthinkingman.kirok.data.prefs.AppSettings())
    var template by remember { mutableStateOf(RecordingType.AUTO) }
    val processed = batch.items.filter { it.existingId == null || it.existingDeleted }
    val cost = settings.sttBudget.let { g -> processed.sumOf { g.estimateMicros(it.durationMs) } }
    val toProcess = processed.size
    GtBottomSheet(onCancel, if (batch.items.size == 1) "파일 가져오기" else "파일 ${batch.items.size}개 가져오기") {
        batch.items.forEach { item ->
            GtListRow(
                title = item.name,
                subtitle = listOfNotNull(
                    Format.duration(item.durationMs),
                    when {
                        item.existingId != null && item.existingDeleted -> "삭제했던 녹음이에요 · 전사 시작을 누르면 다시 가져옵니다"
                        item.existingId != null -> "이미 있는 녹음이에요"
                        else -> null
                    },
                ).joinToString(" · "),
                icon = GtIcons.download,
                onClick = item.existingId?.takeIf { !item.existingDeleted }?.let { id -> onOpen?.let { { it(id) } } },
                chevron = item.existingId != null && !item.existingDeleted && onOpen != null,
            )
        }
        batch.rejected.forEach { (name, why) -> GtListRow(title = name, subtitle = "받지 않음 · ${why.ko}", icon = GtIcons.close) }
        if (toProcess > 0) {
            Spacer(Modifier.height(8.dp))
            Text("요약 템플릿", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp))
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(RecordingType.entries.filter { it != RecordingType.CUSTOM }) { t ->
                    FilterChip(selected = template == t, onClick = { template = t }, label = { Text(t.labelKo) })
                }
            }
            Text(
                "총 ${Format.totalDuration(batch.totalMs)} · 예상 전사 비용 ${settings.costLabel(cost)}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(16.dp),
            )
            if (wifiWaiting) Text("Wi‑Fi에 연결되면 전사를 시작합니다", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (toProcess > 0) {
                GtButton("전사 시작 · 예상 ${settings.costLabel(cost)}", onClick = { onStart(template) }, modifier = Modifier.fillMaxWidth())
                GtButton("목록에만 추가", onClick = onListOnly, variant = ButtonVariant.Secondary, modifier = Modifier.fillMaxWidth())
            }
            GtButton(if (toProcess > 0) "취소" else "닫기", onClick = onCancel, variant = ButtonVariant.Ghost, modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * v3.1 §2.7: the I6 sheet for the device index, with real numbers (remaining budget from the ledger), deleted recordings
 * revived only when ticked, an extra tick above I5, and the Wi-Fi-only line. Up to 200 files: a summary, not a list.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IndexImportConfirmSheet(
    batch: ImportBatch,
    confirm: io.github.stopthinkingman.kirok.data.index.IndexImport.Confirm,
    revive: Set<Long>,
    onToggleRevive: (Long) -> Unit,
    bulkAck: Boolean,
    onBulkAck: (Boolean) -> Unit,
    wifiWaiting: Boolean,
    onStart: (RecordingType) -> Unit,
    onListOnly: () -> Unit,
    onCancel: () -> Unit,
) {
    val settings by androidx.compose.ui.platform.LocalContext.current.graph.settings.settings.collectAsState(initial = io.github.stopthinkingman.kirok.data.prefs.AppSettings())
    var template by remember { mutableStateOf(RecordingType.AUTO) }
    GtBottomSheet(onCancel, "전사 확인") {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("새 녹음 ${confirm.newCount}개 · 총 ${Format.totalDuration(confirm.totalMs)}", style = MaterialTheme.typography.titleMedium)
            Text("예상 전사 비용 ${settings.costLabel(confirm.costMicros)} · 이번 달 남은 예산 ${Money.format(maxOf(confirm.remainingMicros, 0))}")
            if (confirm.liveDuplicates > 0) Text("이미 있는 녹음 ${confirm.liveDuplicates}개는 제외합니다", style = MaterialTheme.typography.bodySmall)
            if (wifiWaiting) Text("Wi‑Fi에 연결되면 전사를 시작합니다", style = MaterialTheme.typography.bodySmall)
        }
        val deleted = batch.items.filter { it.existingId != null && it.existingDeleted }
        if (deleted.isNotEmpty()) {
            Text("삭제했던 녹음 ${deleted.size}개 · 체크한 것만 다시 가져옵니다", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(16.dp, 8.dp))
            deleted.forEach { item ->
                val id = item.existingId!!
                GtListRow(item.name, subtitle = Format.duration(item.durationMs), onClick = { onToggleRevive(id) },
                    trailing = { Checkbox(id in revive, { onToggleRevive(id) }, Modifier.namedByRow()) })
            }
        }
        batch.rejected.forEach { (name, why) -> GtListRow(title = name, subtitle = "제외 · ${why.ko}", icon = GtIcons.close) }
        Text("요약 템플릿", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp))
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(RecordingType.entries.filter { it != RecordingType.CUSTOM }) { t ->
                FilterChip(selected = template == t, onClick = { template = t }, label = { Text(t.labelKo) })
            }
        }
        if (confirm.needsBulkAck) GtListRow(
            "${confirm.newCount + revive.size}개, ${Format.totalDuration(confirm.totalMs)}을 전사합니다",
            subtitle = "한 번에 많은 녹음을 전사합니다. 확인해 주세요.", onClick = { onBulkAck(!bulkAck) },
            trailing = { Checkbox(bulkAck, onBulkAck, Modifier.namedByRow()) },
        )
        confirm.blockReason?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp)) }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            GtButton("전사 시작", onClick = { onStart(template) }, enabled = confirm.canStart, modifier = Modifier.fillMaxWidth())
            GtButton("목록에만 담기", onClick = onListOnly, variant = ButtonVariant.Secondary, modifier = Modifier.fillMaxWidth())
            GtButton("취소", onClick = onCancel, variant = ButtonVariant.Ghost, modifier = Modifier.fillMaxWidth())
        }
    }
}

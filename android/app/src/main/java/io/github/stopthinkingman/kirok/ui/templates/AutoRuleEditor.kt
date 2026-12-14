package io.github.stopthinkingman.kirok.ui.templates

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.summaries.AutoRule
import io.github.stopthinkingman.kirok.data.summaries.AutoRules
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities

/**
 * §6.9 "자동으로 만들 요약": extra templates (max [max]) created right after transcription, next to the primary.
 * Only recordings transcribed after saving are affected; the cost line says how many AI runs one recording uses.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AutoRuleEditor(
    title: String, rule: AutoRule?, max: Int, templates: List<SummaryTemplateEntity>, caps: BridgeCapabilities,
    onChange: (List<String>) -> Unit,
) {
    val selected = rule?.keys.orEmpty()
    val customOf: (Long) -> SummaryTemplateEntity? = { id -> templates.firstOrNull { it.id == id } }
    val options = RecordingType.BUILTIN.filter { it != RecordingType.AUTO }.map { TemplateKey.of(it).key to it.labelKo } +
        templates.filter { it.deletedAtMs == null }.map { TemplateKey.Custom(it.id).key to it.name }
    // Keys in the rule whose template disappeared still show (so the user can remove them).
    val stale = selected.filter { k -> options.none { it.first == k } }.map { it to "삭제된 템플릿" }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text("대표 요약 외에 최대 ${max}개를 더 만듭니다. 저장한 뒤 전사되는 녹음에만 적용됩니다.", style = MaterialTheme.typography.bodySmall)
        FlowRow {
            (options + stale).forEach { (key, label) ->
                val on = key in selected
                val issue = AutoRules.issue(key, caps, customOf)
                FilterChip(
                    selected = on,
                    onClick = { onChange(if (on) selected - key else (selected + key).takeLast(max)) },
                    enabled = on || issue == null,
                    label = { Text(if (issue != null) "$label · ${issue.ko}" else label) },
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
        }
        if (selected.isNotEmpty()) {
            Text("녹음 1건마다 PC 구독 AI를 ${AutoRules.usesPerRecording(rule, caps, customOf)}회 사용합니다.", style = MaterialTheme.typography.bodySmall)
            selected.mapNotNull { k -> AutoRules.issue(k, caps, customOf)?.let { k to it } }.forEach { (k, issue) ->
                Text("⚠ ${options.firstOrNull { it.first == k }?.second ?: "템플릿"}: ${issue.ko} — 건너뜁니다", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

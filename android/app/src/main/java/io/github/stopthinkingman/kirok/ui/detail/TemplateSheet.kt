@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import io.github.stopthinkingman.kirok.network.bridge.ProviderNames
import io.github.stopthinkingman.kirok.ui.common.Format
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.theme.GtIcons

/**
 * "요약 추가" (V3_PLAUD_PLAN.md §6.1): built-in templates + the user's templates. Picking one that already has a chip
 * re-generates it; the previous result stays until the new one succeeds.
 */
@Composable
fun TemplateSheet(
    s: AppSettings, current: String?, existing: Set<String>, templates: List<SummaryTemplateEntity>,
    close: () -> Unit, submit: (String, String?, Boolean) -> Unit,
) {
    val caps = s.bridgeCapabilities
    fun enabled(t: RecordingType) = !t.requiresNewBridge || caps.supportsTemplate(t.wire)
    var key by remember { mutableStateOf(current ?: TemplateKey.of(RecordingType.AUTO).key) }
    var provider by remember { mutableStateOf<String?>(null) }
    var map by remember { mutableStateOf(true) }
    var advanced by remember { mutableStateOf(false) }
    val hints = listOf("내용에 맞게 선택", "용건·약속·할 일", "안건·결정·담당자", "목차·개념·복습", "본문·아이디어·행동", "문답·발언·인사이트", "한 줄 결론·핵심 3~5개")
    val canRun = when (val k = TemplateKey.parse(key)) {
        is TemplateKey.Builtin -> enabled(k.type)
        is TemplateKey.Custom -> caps.customTemplate
        null -> false
    }
    GtBottomSheet(close, "요약 추가", actions = {
        Button({ submit(key, provider, map); close() }, Modifier.fillMaxWidth(), enabled = canRun) {
            Text(if (key in existing) "다시 만들기" else "요약 추가")
        }
    }) {
        Text("기존 요약은 그대로입니다. PC가 꺼져 있으면 기다립니다.")
        RecordingType.BUILTIN.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { t ->
                    val k = TemplateKey.of(t).key
                    GtCard(Modifier.weight(1f), selected = key == k, onClick = if (enabled(t)) ({ key = k }) else null) {
                        GtIcon(Format.typeIcon(t), null)
                        Text(t.labelKo + if (k in existing) " · 있음" else "")
                        Text(if (enabled(t)) hints[t.ordinal] else "브리지 업데이트 필요", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        if (templates.isNotEmpty()) {
            Text("내 템플릿", style = MaterialTheme.typography.titleSmall)
            if (!caps.customTemplate) Text("PC 브리지를 업데이트하면 사용할 수 있습니다", style = MaterialTheme.typography.bodySmall)
            templates.forEach { t ->
                val k = TemplateKey.Custom(t.id).key
                GtCard(Modifier.fillMaxWidth(), selected = key == k, onClick = if (caps.customTemplate) ({ key = k }) else null) {
                    GtIcon(GtIcons.notes, null)
                    Text(t.name + if (k in existing) " · 있음" else "")
                    Text(t.instructions.take(60), style = MaterialTheme.typography.bodySmall, maxLines = 2)
                }
            }
        }
        TextButton({ advanced = !advanced }) { Text(if (advanced) "고급 접기" else "고급") }
        if (advanced) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                (listOf<String?>(null) + AppSettings.ALL_PROVIDERS).forEach { p ->
                    FilterChip(provider == p, { provider = p }, { Text(p?.let(ProviderNames::label) ?: "자동") })
                }
            }
            GtListRow("마인드맵 포함", subtitle = if (!caps.mindmap) "브리지 업데이트 필요" else null) {
                GtSwitch(map && caps.mindmap, { map = it }, caps.mindmap)
            }
        }
    }
}

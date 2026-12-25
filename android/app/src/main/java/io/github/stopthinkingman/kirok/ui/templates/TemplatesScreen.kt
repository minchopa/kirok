@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package io.github.stopthinkingman.kirok.ui.templates

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.templates.TemplateRules
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import kotlinx.coroutines.launch

/** 설정 > 요약 템플릿 (§6.2): 7 built-ins (read-only, duplicable) + up to 30 user templates. */
@Composable
fun TemplatesScreen(settings: AppSettings, back: () -> Unit) {
    val context = LocalContext.current
    val dao = context.graph.db.summaryTemplates()
    val scope = rememberCoroutineScope()
    val mine by dao.observeActive().collectAsState(initial = emptyList())
    var editing by remember { mutableStateOf<SummaryTemplateEntity?>(null) }
    var creating by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    GtScaffold("요약 템플릿", navigationIcon = { GtBackButton(back) }) { padding ->
        Column(Modifier.padding(padding).gtContentWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!settings.bridgeCapabilities.customTemplate) GtBanner("PC 브리지를 업데이트하면 사용할 수 있습니다", "편집·저장은 지금도 할 수 있습니다.", tone = Tone.INFO)
            GtListGroup(title = "내 템플릿 ${mine.size}/${SummaryTemplateEntity.MAX_TEMPLATES}") {
                if (mine.isEmpty()) GtListRow("아직 없습니다", subtitle = "새로 만들거나 내장 템플릿을 복제하세요")
                mine.forEach { t -> GtListRow(t.name, subtitle = t.instructions.take(60), icon = GtIcons.notes, chevron = true, onClick = { editing = t }) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GtButton("새 템플릿", { creating = true }, enabled = mine.size < SummaryTemplateEntity.MAX_TEMPLATES)
                GtButton("붙여 넣어 가져오기", { importing = true }, variant = ButtonVariant.Secondary, enabled = mine.size < SummaryTemplateEntity.MAX_TEMPLATES)
            }
            GtListGroup(title = "내장 템플릿 (읽기 전용)") {
                RecordingType.BUILTIN.filter { it != RecordingType.AUTO }.forEach { t ->
                    GtListRow(t.labelKo, trailing = {
                        TextButton({ editing = SummaryTemplateEntity(name = "${t.labelKo} (복제)", instructions = BUILTIN_HINT[t] ?: t.labelKo) }) { Text("복제해서 편집") }
                    })
                }
            }
        }
    }
    if (creating) TemplateEditor(null, { creating = false }) { e -> scope.launch { dao.insert(e) } }
    editing?.let { t ->
        TemplateEditor(t, { editing = null }, onDelete = if (t.id > 0) ({ scope.launch { dao.update(t.copy(deletedAtMs = System.currentTimeMillis())) } }) else null) { e ->
            scope.launch { if (e.id > 0) dao.update(e) else dao.insert(e) }
        }
    }
    if (importing) ImportSheet({ importing = false }) { shared ->
        editing = SummaryTemplateEntity(
            name = shared.name, instructions = shared.instructions,
            sectionsJson = TemplateRules.encodeSections(shared.sections),
            language = shared.language, includeMindmap = shared.includeMindmap,
        )
        importing = false
        Toast.makeText(context, "가져온 지침을 끝까지 확인한 뒤 저장하세요", Toast.LENGTH_LONG).show()
    }
}

private val BUILTIN_HINT = mapOf(
    RecordingType.CALL to "통화 상대, 용건, 약속한 것, 내 할 일과 상대 할 일을 정리한다.",
    RecordingType.MEETING to "안건별 논의, 결정 사항, 담당자와 기한이 있는 액션 아이템, 미결 사항을 정리한다.",
    RecordingType.LECTURE to "목차, 핵심 개념과 설명, 예시, 복습 질문을 정리한다.",
    RecordingType.MEMO to "말한 내용을 읽기 좋은 본문으로 다듬고 아이디어와 다음 행동을 뽑는다.",
    RecordingType.INTERVIEW to "질문별 답변, 인상적인 발언, 인사이트, 후속 질문을 정리한다.",
    RecordingType.BRIEF to "한 줄 결론과 핵심 3~5개, 할 일을 짧게 정리한다.",
)

@Composable
private fun TemplateEditor(base: SummaryTemplateEntity?, close: () -> Unit, onDelete: (() -> Unit)? = null, save: (SummaryTemplateEntity) -> Unit) {
    val context = LocalContext.current
    var name by remember { mutableStateOf(base?.name.orEmpty()) }
    var instructions by remember { mutableStateOf(base?.instructions.orEmpty()) }
    val sections = remember { mutableStateListOf<String>().apply { addAll(base?.let(TemplateRules::sections).orEmpty()) } }
    var section by remember { mutableStateOf("") }
    var language by remember { mutableStateOf(base?.language.orEmpty()) }
    var mindmap by remember { mutableStateOf(base?.includeMindmap ?: true) }
    val errors = TemplateRules.errors(name, instructions, sections, language)
    GtBottomSheet(close, if (base?.id ?: 0 > 0) "템플릿 편집" else "새 템플릿") {
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("이름") },
            supportingText = { Text("${name.trim().length}/${SummaryTemplateEntity.MAX_NAME}") })
        OutlinedTextField(instructions, { instructions = it }, Modifier.fillMaxWidth(), minLines = 4, label = { Text("무엇을 뽑을까요? (지침)") },
            supportingText = { Text("${instructions.trim().length}/${SummaryTemplateEntity.MAX_INSTRUCTIONS}") })
        Text("섹션(선택, 최대 ${SummaryTemplateEntity.MAX_SECTIONS}개)", style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            sections.forEach { sec -> InputChip(false, { sections.remove(sec) }, { Text("$sec ×") }) }
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            OutlinedTextField(section, { section = it.take(SummaryTemplateEntity.MAX_SECTION) }, Modifier.weight(1f), singleLine = true, label = { Text("섹션 추가") })
            TextButton({ if (section.isNotBlank() && sections.size < SummaryTemplateEntity.MAX_SECTIONS) { sections += section.trim(); section = "" } }) { Text("+") }
        }
        Text("요약 언어", style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TemplateRules.LANGUAGES.forEach { (code, label) -> FilterChip(language == code, { language = code }, { Text(label) }) }
        }
        GtListRow("마인드맵 포함") { GtSwitch(mindmap, { mindmap = it }) }
        errors.firstOrNull()?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        GtButton("저장", {
            save(TemplateRules.build(base, name, base?.icon ?: "notes", instructions, sections, language, mindmap, System.currentTimeMillis()))
            close()
        }, enabled = errors.isEmpty(), modifier = Modifier.fillMaxWidth())
        if (base != null && base.id > 0) {
            TextButton({
                runCatching {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(base.name, TemplateRules.export(base)))
                }
                Toast.makeText(context, "템플릿을 복사했습니다", Toast.LENGTH_SHORT).show()
            }) { Text("텍스트로 내보내기") }
        }
        onDelete?.let { del ->
            TextButton({ del(); close() }) { Text("삭제 (이 템플릿으로 만든 요약은 유지)", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun ImportSheet(close: () -> Unit, onParsed: (TemplateRules.Shared) -> Unit) {
    var text by remember { mutableStateOf("") }
    val parsed = remember(text) { TemplateRules.import(text) }
    GtBottomSheet(close, "템플릿 가져오기") {
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 4, label = { Text("내보낸 텍스트 붙여 넣기") })
        if (text.isNotBlank() && parsed == null) Text("템플릿 형식이 아닙니다", color = MaterialTheme.colorScheme.error)
        parsed?.let { Text("이름: ${it.name}\n지침:\n${it.instructions}\n섹션: ${it.sections.joinToString(" | ")}", style = MaterialTheme.typography.bodySmall) }
        GtButton("편집기로 열기", { parsed?.let(onParsed) }, enabled = parsed != null, modifier = Modifier.fillMaxWidth())
    }
}

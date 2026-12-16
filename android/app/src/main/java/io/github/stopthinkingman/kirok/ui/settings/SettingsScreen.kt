@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.settings

import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.prefs.ThemeMode
import android.widget.Toast
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.common.BridgeConnectSection
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(settings: AppSettings, onBack: () -> Unit, templates: () -> Unit = {}, open: (String) -> Unit = {}, folders: () -> Unit) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val scope = rememberCoroutineScope()
    fun save(block: suspend () -> Unit) { scope.launch { block() } }

    var template by remember { mutableStateOf(false) }
    var revive by remember { mutableStateOf(false) }
    var summaryLang by remember { mutableStateOf(false) }
    if (summaryLang) GtBottomSheet({ summaryLang = false }, "요약 언어") {
        io.github.stopthinkingman.kirok.data.templates.TemplateRules.LANGUAGES.forEach { (code, label) ->
            GtListRow(label, onClick = { save { repo.setSummaryLanguage(code) }; summaryLang = false },
                trailing = { if (settings.summaryLanguage == code) Text("✓") })
        }
    }
    if (revive) GtConfirmDialog("삭제한 녹음을 다시 표시할까요?", "미처리 목록에 추가합니다. 삭제한 전사문과 요약은 복원되지 않으며 자동 처리하지 않습니다.", "다시 표시", {
        revive = false
        save {
            val count = context.graph.recordings.deleter.reviveAll().size
            Toast.makeText(context, "${count}개를 다시 표시합니다", Toast.LENGTH_SHORT).show()
        }
    }, { revive = false }, destructive = false)
    if (template) GtBottomSheet({ template = false }, "기본 템플릿") {
        RecordingType.BUILTIN.forEach { t ->
            val supported = !t.requiresNewBridge || settings.bridgeCapabilities.supportsTemplate(t.wire)
            GtListRow(t.labelKo, enabled = supported, subtitle = if (!supported) "브리지 업데이트 필요" else null,
                value = if (t == settings.defaultTemplate) "현재" else null, onClick = {
                    save { repo.setDefaultTemplate(t) }
                    template = false
                })
        }
    }
    val messages = remember { androidx.compose.material3.SnackbarHostState() }
    GtScaffold("설정", snackbarHostState = messages, navigationIcon = { GtBackButton(onBack) }) { padding ->
        Column(Modifier.padding(padding).gtContentWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            GtSegmented(ThemeMode.entries.map { it.labelKo }, settings.themeMode.ordinal, { save { repo.setThemeMode(ThemeMode.entries[it]) } })
            GtListGroup(title = "자동 처리", footer = "설치 이전 녹음은 자동 처리하지 않습니다. 통화 폴더는 통화 템플릿을 사용합니다.") {
                GtListRow("음성 녹음 자동 처리") { GtSwitch(settings.autoVoice, { save { repo.setAutoVoice(it) } }) }
                GtListRow("통화 녹음 자동 처리") { GtSwitch(settings.autoCall, { save { repo.setAutoCall(it) } }) }
                NumericRow("최소 길이 (초)", settings.minDurationSec.toString(), 3600.0) { save { repo.setMinDurationSec(it.toInt()) } }
                GtListRow("기본 템플릿", value = settings.defaultTemplate.labelKo, chevron = true, onClick = { template = true })
                GtListRow("요약 템플릿", subtitle = "내 템플릿 만들기·편집", chevron = true, onClick = templates)
                val language = io.github.stopthinkingman.kirok.data.templates.TemplateRules.LANGUAGES.firstOrNull { it.first == settings.summaryLanguage }?.second ?: "전사문과 같게"
                GtListRow("요약 언어", subtitle = if (settings.bridgeCapabilities.summaryLanguage) "템플릿에 정한 언어가 우선합니다" else "브리지 업데이트 필요",
                    value = language, chevron = true, onClick = { summaryLang = true })
                val customs by context.graph.db.summaryTemplates().observeActive().collectAsState(initial = emptyList())
                val global = io.github.stopthinkingman.kirok.data.summaries.AutoRules.decode(settings.globalAutoRule)
                io.github.stopthinkingman.kirok.ui.templates.AutoRuleEditor("모든 녹음에 추가로 만들 요약", global, io.github.stopthinkingman.kirok.data.summaries.AutoRules.MAX_GLOBAL_EXTRA, customs, settings.bridgeCapabilities) { keys ->
                    save { repo.setGlobalAutoRule(io.github.stopthinkingman.kirok.data.summaries.AutoRules.encode(keys, io.github.stopthinkingman.kirok.data.summaries.AutoRules.MAX_GLOBAL_EXTRA, global, System.currentTimeMillis())) }
                }
            }
            GtListGroup(title = "감지 폴더") {
                val sourceCount by androidx.compose.ui.platform.LocalContext.current.graph.sources.observe()
                    .collectAsState(initial = emptyList())
                GtListRow("감지 폴더", value = "${sourceCount.count { it.removedAtMs == null && !it.isExclude }}개", chevron = true, onClick = folders)
            }
            GtListGroup(title = "녹음", footer = "앱에서 녹음한 파일은 Recordings/Kirok 폴더에 저장됩니다.") {
                GtListRow("홈에 녹음 버튼 표시") { GtSwitch(settings.showRecordButton, { save { repo.setShowRecordButton(it) } }) }
                GtListRow("녹음 후 자동 처리", subtitle = "끄면 목록에만 추가합니다") { GtSwitch(settings.recordAutoProcess, { save { repo.setRecordAutoProcess(it) } }) }
            }
            GtListGroup(title = "전사 엔진") {
                Column(Modifier.padding(12.dp)) {
                    EnginePanel(settings, messages = messages)
                }
                NumericRow("월간 전사 예산 (USD)", (settings.monthlyBudgetMicros / Money.MICROS_PER_USD.toDouble()).toString(), 1e12, true, subtitle = if (settings.sttEngine.microsPerMinute == 0L) "로컬 전사는 예산을 쓰지 않아요" else null) {
                    save { repo.setMonthlyBudgetMicros(Money.usdToMicros(it)) }
                }
            }
            GtListGroup(title = "요약 유형") {
                GtListRow("통화 폴더는 항상 통화로 고정") {
                    GtSwitch(settings.lockCalls, { on -> save { repo.setLockCalls(on) } })
                }
            }
            GtListGroup(title = "네트워크", footer = "켜면 모바일 데이터·테더링에서는 전사, 요약, 정리본, 질문을 보내지 않습니다. Wi‑Fi에 연결되면 전사와 요약은 자동으로 이어집니다.") {
                GtListRow("Wi‑Fi에서만 전사·요약 실행") {
                    GtSwitch(settings.wifiOnly, { on ->
                        save {
                            repo.setWifiOnly(on)
                            // Off: both queues run at once. On: the running item finishes, the rest is held (§1.5).
                            WorkScheduler.onNetworkPolicyChanged(context)
                        }
                    })
                }
                NumericRow("셀룰러 한도 (MB)", (settings.cellularLimitBytes / 1_048_576).toString(), 1e12,
                    enabled = !settings.wifiOnly, subtitle = if (settings.wifiOnly) "Wi‑Fi 전용이 켜져 있어 적용되지 않습니다" else null) {
                    save { repo.setCellularLimitBytes(it.toLong() * 1_048_576) }
                }
            }
            GtListGroup(title = "PC 브리지") {
                Column(Modifier.padding(12.dp)) {
                    BridgeConnectSection(settings.bridgeUrl, settings.bridgeToken) {
                        WorkScheduler.enqueueSummarizePending(context)
                    }
                    ProviderOrder(settings.providerPriority) { save { repo.setProviderPriority(it) } }
                }
            }
            GtListGroup(title = "용어집") {
                val terms by context.graph.glossary.observe().collectAsState(initial = emptyList())
                GtListRow("용어집", subtitle = "이름·전문 용어·잘못 들리는 표기", value = "${terms.size}개", chevron = true, onClick = { open("glossary") })
            }
            GtListGroup(title = "정리") {
                GtListRow("태그 관리", subtitle = "이름 바꾸기·합치기·삭제", chevron = true, onClick = { open("tags") })
            }
            VoiceSettingsGroup(settings, messages = messages, open = open)
            GtListGroup(title = "백업") {
                GtListRow("백업 및 복원", subtitle = when {
                    settings.backupPcEnabled && settings.backupLastOkMs > 0 -> "PC 백업 켜짐"
                    settings.backupPcEnabled -> "PC 백업 켜짐 · 아직 백업 전"
                    else -> "PC·파일로 백업하고 새 기기에서 복원"
                }, chevron = true, onClick = { open("backup") })
            }
            GtListGroup(title = "저장 공간", footer = "다른 앱에서 공유로 가져온 녹음은 앱 안에 사본으로 보관됩니다. 녹음을 삭제하면 사본도 함께 삭제됩니다.") {
                var copies by remember { mutableStateOf<Long?>(null) }
                LaunchedEffect(Unit) {
                    copies = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { context.graph.imports.copiesBytes() }.getOrNull() }
                }
                GtListRow("가져온 사본", value = copies?.let { android.text.format.Formatter.formatShortFileSize(context, it) } ?: "계산 중…")
            }
            GtListGroup(title = androidx.compose.ui.res.stringResource(io.github.stopthinkingman.kirok.R.string.help_group),
                footer = androidx.compose.ui.res.stringResource(io.github.stopthinkingman.kirok.R.string.help_disclaimer)) {
                val shown = androidx.compose.ui.res.stringResource(io.github.stopthinkingman.kirok.R.string.help_checklist_shown)
                GtListRow(androidx.compose.ui.res.stringResource(io.github.stopthinkingman.kirok.R.string.help_checklist),
                    subtitle = androidx.compose.ui.res.stringResource(io.github.stopthinkingman.kirok.R.string.help_checklist_sub), onClick = {
                        save { repo.setChecklistHidden(false) }
                        Toast.makeText(context, shown, Toast.LENGTH_SHORT).show()
                    })
                GtListRow(androidx.compose.ui.res.stringResource(io.github.stopthinkingman.kirok.R.string.help_key),
                    subtitle = androidx.compose.ui.res.stringResource(io.github.stopthinkingman.kirok.R.string.help_key_sub), chevron = true, onClick = {
                        io.github.stopthinkingman.kirok.ui.onboarding.openUrl(context, io.github.stopthinkingman.kirok.ui.onboarding.KeyRules.AI_STUDIO_URL)
                    })
            }
            GtListGroup(title = "정보") {
                GtListRow("현재 버전", subtitle = io.github.stopthinkingman.kirok.BuildConfig.VERSION_NAME)
                if (io.github.stopthinkingman.kirok.BuildConfig.ENABLE_SELF_UPDATE) io.github.stopthinkingman.kirok.ui.UpdateSettings()
            }
            GtListGroup(title = "개인정보") {
                GtListRow("삭제한 녹음 다시 표시", onClick = { revive = true })
                GtListRow("데이터 전송 동의 철회", subtitle = "자동 감지와 전송을 중단합니다. 기록은 기기에 남습니다.", onClick = {
                    save {
                        WorkScheduler.cancelBackground(context)
                        repo.setConsent(false)
                    }
                })
            }
        }
    }
}

@Composable
private fun NumericRow(
    label: String, value: String, max: Double, decimal: Boolean = false,
    enabled: Boolean = true, subtitle: String? = null, save: (Double) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    GtListRow(label, value = value, subtitle = subtitle, enabled = enabled, chevron = enabled, onClick = { if (enabled) open = true })
    if (open) GtBottomSheet({ open = false }, label) {
        var text by remember { mutableStateOf(value) }
        val number = text.toDoubleOrNull()?.takeIf { it in 0.0..max && (decimal || it % 1 == 0.0) }
        OutlinedTextField(text, { text = it }, singleLine = true, isError = number == null,
            keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number))
        Button({ number?.let(save); open = false }, enabled = number != null) { Text("적용") }
    }
}

@Composable
internal fun SecretField(label: String, value: String, onSave: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            text, { text = it }, label = { Text(label) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { onSave(text) }, enabled = text != value) { Text("저장") }
    }
}

@Composable
private fun ProviderOrder(order: List<String>, onChange: (List<String>) -> Unit) {
    Text("요약 모델 우선순위 (앞에서부터 시도)", style = MaterialTheme.typography.bodySmall)
    val full = order + AppSettings.ALL_PROVIDERS.filter { it !in order }
    full.forEachIndexed { i, p ->
        val enabled = p in order
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${i + 1}. $p", Modifier.weight(1f))
            TextButton(onClick = {
                val l = full.toMutableList(); l.removeAt(i); l.add(i - 1, p); onChange(l.filter { it in order || it == p })
            }, enabled = i > 0 && enabled) { Text("위로") }
            Switch(enabled, { on -> onChange(if (on) order + p else (order - p).ifEmpty { order }) })
        }
    }
}

@Composable
private fun VocabularyEditor(words: List<String>, onChange: (List<String>) -> Unit) {
    var text by remember(words) { mutableStateOf(words.joinToString("\n")) }
    val count = text.lines().count { it.isNotBlank() }
    Text("전문 용어·이름을 한 줄에 하나씩 (최대 ${AppSettings.MAX_VOCABULARY}개). 통화 상대 이름은 자동으로 추가됩니다.", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(text, { text = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp), supportingText = { Text("$count / ${AppSettings.MAX_VOCABULARY}") }, isError = count > AppSettings.MAX_VOCABULARY)
    Button(onClick = { onChange(text.lines()) }) { Text("어휘 저장") }
}

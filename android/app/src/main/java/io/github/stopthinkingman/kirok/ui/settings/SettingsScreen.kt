@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.R
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.prefs.ThemeMode
import io.github.stopthinkingman.kirok.data.summaries.AutoRules
import io.github.stopthinkingman.kirok.data.templates.TemplateRules
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.common.BridgeConnectSection
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.onboarding.openUrl
import io.github.stopthinkingman.kirok.ui.templates.AutoRuleEditor
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Headers of the backup screen, in their order. Addresses and the search lead to them. */
internal object BackupGroups {
    const val DRIVE = "Google Drive"
    const val PC = "PC"
    const val FILES = "파일·폴더"
    const val CONTENT = "백업 내용"
    const val RESTORE = "복원"
}

/** Categories of 설정, opened directly as `settings/<route>`. */
enum class SettingsSection(val route: String, val title: String) {
    STT("stt", "전사 모델"),
    RECORDING("recording", "자동 처리 및 녹음"),
    SUMMARY("summary", "요약 및 템플릿"),
    BRIDGE("bridge", "AI 분석 및 PC 브리지"),
    VOICE("voice", "화자 · 음성 지문"),
    DATA("data", "녹음 폴더 및 용어집"),
    NETWORK("network", "네트워크"),
    HELP("help", "도움말"),
    PRIVACY("privacy", "개인정보"),
    ABOUT("about", "앱 정보 및 업데이트"),
    LICENSES("licenses", "오픈소스 라이선스"),
    BACKUP("backup", "백업"),
    DISPLAY("display", "화면 모드");

    val path: String get() = "settings/$route"

    companion object {
        /** The two categories v0.12.0 had for backup: still in saved states and old links. */
        const val OLD_DRIVE = "drive-backup"
        const val OLD_PC_FILES = "pc-file-backup"
        fun of(route: String?): SettingsSection? =
            entries.firstOrNull { it.route == route } ?: BACKUP.takeIf { route == OLD_DRIVE || route == OLD_PC_FILES }

        fun ofPath(path: String): Pair<SettingsSection, String?>? =
            path.removePrefix("settings/").takeIf { it != path }?.let { r -> of(r)?.let { it to groupOf(r) } }

        /** The part of the category an address leads to; null: its beginning. */
        fun groupOf(route: String?): String? = when (route) {
            OLD_DRIVE -> BackupGroups.DRIVE
            OLD_PC_FILES -> BackupGroups.PC
            else -> null
        }
    }
}

/** Screens below a category. The settings screen shows them in place of the category: in the right pane when there are two. */
enum class SettingsSub(val route: String, val section: SettingsSection) {
    FOLDERS("folders", SettingsSection.DATA),
    GLOSSARY("glossary", SettingsSection.DATA),
    TAGS("tags", SettingsSection.DATA),
    TRASH("trash", SettingsSection.DATA),
    TEMPLATES("templates", SettingsSection.SUMMARY),
    DETECT_LOG("detect-log", SettingsSection.HELP),
    VOICES("voices", SettingsSection.VOICE),
    VOICE_ADD("voices/add", SettingsSection.VOICE);

    companion object {
        fun of(route: String?): SettingsSub? = entries.firstOrNull { it.route == route }
    }
}

const val PRIVACY_POLICY_URL = "https://github.com/minchopa/kirok/blob/main/PRIVACY_POLICY.md"

/** The cards of one category. Backup has its own screen. */
@Composable
internal fun SettingsSectionContent(section: SettingsSection, settings: AppSettings, messages: SnackbarHostState, open: (String) -> Unit) {
    when (section) {
        SettingsSection.STT -> SttSection(settings, messages)
        SettingsSection.RECORDING -> RecordingSection(settings)
        SettingsSection.SUMMARY -> SummarySection(settings) { open(SettingsSub.TEMPLATES.route) }
        SettingsSection.BRIDGE -> BridgeSection(settings, messages)
        SettingsSection.VOICE -> VoiceSettingsGroup(settings, messages = messages, open = open)
        SettingsSection.DATA -> DataSection(open)
        SettingsSection.DISPLAY -> DisplaySection(settings)
        SettingsSection.NETWORK -> NetworkSection(settings)
        SettingsSection.HELP -> HelpSection(open)
        SettingsSection.PRIVACY -> PrivacySection(settings)
        SettingsSection.ABOUT -> AboutSection()
        SettingsSection.LICENSES -> LicensesSection()
        SettingsSection.BACKUP -> Unit
    }
}

@Composable
private fun DisplaySection(settings: AppSettings) {
    val repo = LocalContext.current.graph.settings
    val save = rememberSave()
    SettingsGroup {
        ThemeMode.entries.forEach { mode ->
            SettingsChoiceRow(mode.labelKo, settings.themeMode == mode) { save { repo.setThemeMode(mode) } }
        }
    }
}

@Composable
private fun rememberSave(): (suspend () -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    return { block -> scope.launch { block() } }
}

@Composable
private fun SttSection(settings: AppSettings, messages: SnackbarHostState) {
    val repo = LocalContext.current.graph.settings
    val save = rememberSave()
    EnginePanel(settings, messages = messages)
    SettingsGroup(header = "예산", footer = if (settings.sttEngine.microsPerMinute == 0L) "로컬 전사는 예산을 쓰지 않습니다." else null) {
        NumericRow("월간 전사 예산 (USD)", (settings.monthlyBudgetMicros / Money.MICROS_PER_USD.toDouble()).toString(), 1e12, true) {
            save { repo.setMonthlyBudgetMicros(Money.usdToMicros(it)) }
        }
    }
    SettingsGroup(header = "다시 보내기", footer = "응답을 받지 못하면 자동으로 한 번 더 보냅니다. 요금이 두 번 나갈 수 있습니다.") {
        SettingsSwitchRow("실패하면 한 번 더 보내기", settings.autoResend, { on -> save { repo.setAutoResend(on) } })
    }
}

@Composable
private fun RecordingSection(settings: AppSettings) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val save = rememberSave()
    SettingsGroup(header = "자동 처리", footer = "설치 이전 녹음은 자동 처리하지 않습니다.") {
        SettingsSwitchRow("음성 녹음 자동 처리", settings.autoVoice, { save { repo.setAutoVoice(it) } })
        SettingsSwitchRow("통화 녹음 자동 처리", settings.autoCall, { save { repo.setAutoCall(it) } })
        NumericRow("최소 길이 (초)", settings.minDurationSec.toString(), 3600.0) { save { repo.setMinDurationSec(it.toInt()) } }
    }
    SettingsGroup(header = "앱에서 녹음", footer = "Recordings/Kirok 폴더에 저장됩니다.") {
        SettingsSwitchRow("홈에 녹음 버튼 표시", settings.showRecordButton, { save { repo.setShowRecordButton(it) } })
        SettingsSwitchRow("녹음 후 자동 처리", settings.recordAutoProcess, { save { repo.setRecordAutoProcess(it) } })
    }
    SettingsGroup(header = "저장 공간", footer = "공유로 가져온 녹음의 사본이며, 녹음을 삭제하면 함께 지워집니다.") {
        var copies by remember { mutableStateOf<Long?>(null) }
        LaunchedEffect(Unit) {
            copies = withContext(Dispatchers.IO) { runCatching { context.graph.imports.copiesBytes() }.getOrNull() }
        }
        SettingsRow("가져온 사본", value = copies?.let { android.text.format.Formatter.formatShortFileSize(context, it) } ?: "계산 중…")
    }
}

@Composable
private fun SummarySection(settings: AppSettings, templates: () -> Unit) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val save = rememberSave()
    var template by rememberSaveable { mutableStateOf(false) }
    var summaryLang by rememberSaveable { mutableStateOf(false) }
    if (summaryLang) GtBottomSheet({ summaryLang = false }, "요약 언어") {
        SettingsGroup {
            TemplateRules.LANGUAGES.forEach { (code, label) ->
                SettingsRow(label, onClick = { save { repo.setSummaryLanguage(code) }; summaryLang = false },
                    trailing = { if (settings.summaryLanguage == code) Text("✓", color = Gt.colors.textAccent) })
            }
        }
    }
    if (template) GtBottomSheet({ template = false }, "기본 템플릿") {
        SettingsGroup {
            RecordingType.BUILTIN.forEach { t ->
                val supported = !t.requiresNewBridge || settings.bridgeCapabilities.supportsTemplate(t.wire)
                SettingsRow(t.labelKo, enabled = supported, subtitle = if (!supported) "브리지 업데이트 필요" else null,
                    value = if (t == settings.defaultTemplate) "현재" else null, onClick = {
                        save { repo.setDefaultTemplate(t) }
                        template = false
                    })
            }
        }
    }
    val language = TemplateRules.LANGUAGES.firstOrNull { it.first == settings.summaryLanguage }?.second ?: "전사문과 같게"
    SettingsGroup(header = "요약", footer = if (settings.bridgeCapabilities.summaryLanguage) "템플릿에 정한 언어가 우선합니다." else "요약 언어는 PC 브리지 업데이트가 필요합니다.") {
        SettingsRow("기본 템플릿", value = settings.defaultTemplate.labelKo, chevron = true, onClick = { template = true })
        SettingsRow("요약 템플릿", value = "편집", chevron = true, onClick = templates)
        SettingsRow("요약 언어", value = language, chevron = true, onClick = { summaryLang = true })
    }
    SettingsGroup(header = "요약 유형") {
        SettingsSwitchRow("통화 폴더는 항상 통화로 고정", settings.lockCalls, { on -> save { repo.setLockCalls(on) } })
    }
    SettingsCard(header = "추가 요약") {
        val customs by context.graph.db.summaryTemplates().observeActive().collectAsState(initial = emptyList())
        val global = AutoRules.decode(settings.globalAutoRule)
        AutoRuleEditor("모든 녹음에 추가로 만들 요약", global, AutoRules.MAX_GLOBAL_EXTRA, customs, settings.bridgeCapabilities) { keys ->
            save { repo.setGlobalAutoRule(AutoRules.encode(keys, AutoRules.MAX_GLOBAL_EXTRA, global, System.currentTimeMillis())) }
        }
    }
}

@Composable
private fun BridgeSection(settings: AppSettings, messages: SnackbarHostState) {
    val context = LocalContext.current
    SettingsCard(header = "연결") {
        BridgeConnectSection(settings.bridgeUrl, settings.bridgeToken) {
            WorkScheduler.enqueueSummarizePending(context)
        }
    }
    SettingsCard(header = "구독 CLI · 자동 저장") {
        PcSubscriptionStatus(settings)
    }
    WebViewerGroup(settings, messages)
    AutomationLevelGroup(settings)
}

@Composable
private fun DataSection(open: (String) -> Unit) {
    val g = LocalContext.current.graph
    val sources by g.sources.observe().collectAsState(initial = emptyList())
    val terms by g.glossary.observe().collectAsState(initial = emptyList())
    SettingsGroup {
        SettingsRow("감지 폴더", value = SettingsSummary.count(sources.count { it.removedAtMs == null && !it.isExclude }),
            chevron = true, onClick = { open(SettingsSub.FOLDERS.route) })
    }
    SettingsGroup(footer = "용어집에 이름과 전문 용어를 넣으면 전사가 정확해집니다.") {
        SettingsRow("용어집", value = SettingsSummary.count(terms.size), chevron = true, onClick = { open(SettingsSub.GLOSSARY.route) })
        SettingsRow("태그 관리", chevron = true, onClick = { open(SettingsSub.TAGS.route) })
    }
    val tombstones by remember { g.db.recordings().observeTombstones() }.collectAsState(initial = emptyList())
    SettingsGroup(footer = "지운 녹음은 30일 동안 복원할 수 있습니다.") {
        SettingsRow("휴지통", value = SettingsSummary.count(tombstones.count(RecordingDeleter::inTrash)),
            chevron = true, onClick = { open(SettingsSub.TRASH.route) })
    }
}

@Composable
private fun NetworkSection(settings: AppSettings) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val save = rememberSave()
    SettingsGroup(footer = "켜면 모바일 데이터(무제한 요금제 포함)와 테더링에서는 전사·요약·질문을 보내지 않습니다.") {
        SettingsSwitchRow("Wi‑Fi에서만 전사·요약", settings.wifiOnly, { on ->
            save {
                repo.setWifiOnly(on)
                // Off: both queues run at once. On: the running item finishes, the rest is held (§1.5).
                WorkScheduler.onNetworkPolicyChanged(context)
            }
        })
        NumericRow("셀룰러 한도 (MB)", (settings.cellularLimitBytes / 1_048_576).toString(), 1e12,
            enabled = !settings.wifiOnly, subtitle = if (settings.wifiOnly) "Wi‑Fi 전용일 때는 적용되지 않음" else null) {
            save { repo.setCellularLimitBytes(it.toLong() * 1_048_576) }
        }
    }
}

@Composable
private fun HelpSection(open: (String) -> Unit) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val save = rememberSave()
    val shown = stringResource(R.string.help_checklist_shown)
    var selectedGuide by remember { mutableStateOf<ApiKeyGuides.ProviderGuide?>(null) }
    var localGuideOpen by rememberSaveable { mutableStateOf(false) }

    selectedGuide?.let { guide ->
        ApiKeyGuideSheet(
            provider = guide,
            onDismiss = { selectedGuide = null },
            onOpenStt = {
                selectedGuide = null
                open(SettingsSection.STT.path)
            },
        )
    }
    if (localGuideOpen) {
        LocalSttGuideSheet(
            onDismiss = { localGuideOpen = false },
            onOpenStt = {
                localGuideOpen = false
                open(SettingsSection.STT.path)
            },
        )
    }

    SettingsGroup {
        SettingsRow(
            stringResource(R.string.help_checklist),
            subtitle = stringResource(R.string.help_checklist_sub),
            onClick = {
                save { repo.setChecklistHidden(false) }
                Toast.makeText(context, shown, Toast.LENGTH_SHORT).show()
            },
        )
    }
    SettingsGroup {
        SettingsRow("녹음 감지 진단", subtitle = "새 녹음을 언제, 어떻게 찾았는지 봅니다", chevron = true, onClick = { open(SettingsSub.DETECT_LOG.route) })
    }
    SettingsGroup(header = stringResource(R.string.help_speakers), footer = stringResource(R.string.help_speakers_body)) {
        SettingsRow(stringResource(R.string.help_speakers_open), chevron = true, onClick = { open(SettingsSection.VOICE.path) })
    }
    SettingsGroup(header = stringResource(R.string.help_key), footer = ApiKeyGuides.NO_KEY_NOTE) {
        ApiKeyGuides.providers.forEach { provider ->
            SettingsRow(
                title = provider.name,
                subtitle = provider.subtitle,
                chevron = true,
                onClick = { selectedGuide = provider },
            )
        }
    }
    SettingsGroup(header = "무료 PC 로컬 전사 안내") {
        SettingsRow(
            title = ApiKeyGuides.localCohereGuide.name,
            subtitle = ApiKeyGuides.localCohereGuide.subtitle,
            chevron = true,
            onClick = { localGuideOpen = true },
        )
    }
    SettingsFooter(stringResource(R.string.help_disclaimer))
}

@Composable
private fun PrivacySection(settings: AppSettings) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val save = rememberSave()
    var revive by rememberSaveable { mutableStateOf(false) }
    var withdraw by rememberSaveable { mutableStateOf(false) }
    if (revive) GtConfirmDialog("영구 삭제한 녹음을 다시 표시할까요?", "미처리 목록에 추가합니다. 삭제한 전사문과 요약은 복원되지 않으며 자동 처리하지 않습니다. 휴지통의 녹음은 휴지통에서 복원합니다.", "다시 표시", {
        revive = false
        save {
            val count = context.graph.deletes.reviveAll()
            Toast.makeText(context, "${count}개를 다시 표시합니다", Toast.LENGTH_SHORT).show()
        }
    }, { revive = false }, destructive = false)
    if (withdraw) GtConfirmDialog("데이터 전송 동의를 철회할까요?", "자동 감지와 전송을 중단합니다. 기록은 기기에 남습니다.", "철회", {
        withdraw = false
        // Not in the scope of the screen: leaving it right after the press must not keep the consent.
        (context.applicationContext as io.github.stopthinkingman.kirok.KirokApp).appScope.launch {
            WorkScheduler.cancelBackground(context.applicationContext)
            repo.setConsent(false)
        }
    }, { withdraw = false }, destructive = true)
    SettingsGroup {
        SettingsRow("개인정보처리방침", chevron = true, onClick = { openUrl(context, PRIVACY_POLICY_URL) })
        SettingsRow("영구 삭제한 녹음 다시 표시", chevron = true, onClick = { revive = true })
    }
    if (io.github.stopthinkingman.kirok.report.ReportSending.offered) io.github.stopthinkingman.kirok.ui.report.ReportSettings(settings)
    SettingsGroup(footer = "자동 감지와 전송을 중단합니다. 기록은 기기에 남습니다.") {
        SettingsRow("데이터 전송 동의 철회", titleColor = Gt.colors.error, onClick = { withdraw = true })
    }
}

@Composable
private fun AboutSection() {
    SettingsGroup {
        SettingsRow("현재 버전", value = BuildConfig.VERSION_NAME)
        if (BuildConfig.ENABLE_SELF_UPDATE) io.github.stopthinkingman.kirok.ui.UpdateSettings()
    }
}

@Composable
private fun LicensesSection() {
    val context = LocalContext.current
    val g = context.graph
    val sections = remember {
        LicenseNotices.sections(g.sttCatalog, io.github.stopthinkingman.kirok.voice.VoiceModels.candidates)
    }
    sections.forEach { section ->
        SettingsGroup(header = section.title) {
            section.entries.forEach { e ->
                SettingsRow(e.name, subtitle = listOf(e.license, e.note).filter { it.isNotBlank() }.joinToString("\n"),
                    chevron = e.url.isNotBlank(), onClick = if (e.url.isNotBlank()) ({ openUrl(context, e.url) }) else null)
            }
        }
    }
    SettingsCard(header = "MIT License (ONNX Runtime)") {
        Text(LicenseNotices.MIT_TEXT, style = Gt.type.caption.copy(fontWeight = io.github.stopthinkingman.kirok.ui.theme.GtType.W400), color = Gt.colors.textSecondary)
    }
    SettingsCard(header = "Apache License 2.0") {
        Text(LicenseNotices.THREE_D_SPEAKER_NOTICE + "\n\n" + LicenseNotices.APACHE_TEXT,
            style = Gt.type.caption.copy(fontWeight = io.github.stopthinkingman.kirok.ui.theme.GtType.W400), color = Gt.colors.textSecondary)
    }
    var apacheFull by rememberSaveable { mutableStateOf(false) }
    SettingsGroup {
        SettingsRow("Apache License 2.0 전문", value = if (apacheFull) "접기" else "펼치기", onClick = { apacheFull = !apacheFull })
    }
    if (apacheFull) SettingsCard {
        val full = remember { LicenseNotices.paragraphs(context.assets.open(LicenseNotices.APACHE_FULL_ASSET).bufferedReader().use { it.readText() }) }
        Text(full, style = Gt.type.caption.copy(fontWeight = io.github.stopthinkingman.kirok.ui.theme.GtType.W400), color = Gt.colors.textSecondary)
    }
    SettingsGroup(footer = "모델은 앱에 들어 있지 않고 필요할 때 내려받습니다.") {
        SettingsRow("전체 고지 보기", chevron = true, onClick = { openUrl(context, LicenseNotices.FULL_NOTICES_URL) })
    }
}

@Composable
private fun NumericRow(
    label: String, value: String, max: Double, decimal: Boolean = false,
    enabled: Boolean = true, subtitle: String? = null, save: (Double) -> Unit,
) {
    // Kept outside the sheet: what is typed survives folding the device. Null = the sheet is closed.
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    SettingsRow(label, value = value, subtitle = subtitle, enabled = enabled, chevron = enabled, onClick = { if (enabled) draft = value })
    draft?.let { text ->
        GtBottomSheet({ draft = null }, label) {
            val number = text.toDoubleOrNull()?.takeIf { it in 0.0..max && (decimal || it % 1 == 0.0) }
            OutlinedTextField(text, { draft = it }, singleLine = true, isError = number == null,
                keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number))
            Button({ number?.let(save); draft = null }, enabled = number != null) { Text("적용") }
        }
    }
}

@Composable
internal fun SecretField(label: String, value: String, onSave: (String) -> Unit) {
    var text by rememberSecretDraft(label, value)
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            text, { text = it }, label = { Text(label) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { onSave(text) }, enabled = text != value) { Text("저장") }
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

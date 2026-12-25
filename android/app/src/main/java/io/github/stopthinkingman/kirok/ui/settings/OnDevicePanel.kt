package io.github.stopthinkingman.kirok.ui.settings

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.ProviderStatus
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttModelSpec
import io.github.stopthinkingman.kirok.ui.components.ButtonSize
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBadge
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtCard
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtSwitch
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.ui.onboarding.openUrl
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private fun formatSize(bytes: Long): String =
    if (bytes >= 1_073_741_824L) String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
    else String.format(Locale.US, "%.0f MB", bytes / 1_048_576.0)

/** "API 비용 0원 모드" preset + readiness checklist (transcription on this phone, summaries on the PC subscription). */
@Composable
internal fun ZeroCostModeCard(s: AppSettings, messages: SnackbarHostState?, onboarding: Boolean = false) {
    val context = LocalContext.current
    val g = context.graph
    val repo = g.settings
    val scope = rememberCoroutineScope()
    val catalog = remember { g.sttCatalog }
    val flavor = BuildConfig.FLAVOR
    val selected = catalog.resolveModel(s.sttOnDeviceModel, flavor) ?: catalog.models.first()
    val modelReady = g.sttModels.isReady(selected.id)
    val isZero = s.sttEngine == SttEngineId.ON_DEVICE

    var providers by remember { mutableStateOf<List<ProviderStatus>?>(null) }
    var healthOk by remember { mutableStateOf<Boolean?>(null) }
    var healthError by remember { mutableStateOf<String?>(null) }
    var probing by remember { mutableStateOf(false) }
    LaunchedEffect(s.bridgeUrl, s.bridgeToken) {
        if (!s.bridgeConfigured) {
            providers = null
            healthOk = null
            healthError = null
            probing = false
            return@LaunchedEffect
        }
        probing = true
        healthError = null
        try {
            val h = g.bridgeProbe(s.bridgeUrl, s.bridgeToken).health()
            providers = h.providers
            healthOk = h.ok
            repo.setBridgeCapabilities(s, h.capabilities)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            providers = null
            healthOk = false
            healthError = "PC 브리지에 연결할 수 없어요"
        } finally {
            probing = false
        }
    }

    val body: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            Column(Modifier.weight(1f)) {
                Text("API 비용 0원 모드", style = Gt.type.label)
                Text(
                    "전사는 이 기기에서 무료로, 요약은 내 PC 구독으로. API 키를 입력하지 않아도 돼요.",
                    style = Gt.type.supporting,
                )
            }
            if (isZero) GtBadge("켜짐", Tone.SUCCESS)
        }
        if (!isZero) {
            Spacer(Modifier.height(GtSpace.sm))
            GtButton(
                "API 비용 0원 모드로 설정",
                onClick = {
                    scope.launch {
                        repo.setSttOnDeviceModel(catalog.defaultModelId(flavor).orEmpty())
                        repo.selectEngine(SttEngineId.ON_DEVICE)
                        messages?.showSnackbar("전사 엔진을 이 기기로 바꿨어요. 아래에서 모델을 내려받아 주세요.")
                    }
                },
                Modifier.fillMaxWidth(),
                variant = ButtonVariant.Secondary,
                size = ButtonSize.Lg,
            )
        } else {
            Spacer(Modifier.height(GtSpace.sm))
            CheckLine("전사 모델", if (modelReady) "준비됨 · ${selected.label}" else "모델을 내려받아 주세요", modelReady)
            val bridgeLabel = when {
                !s.bridgeConfigured -> "PC를 연결해 주세요"
                probing -> "확인 중…"
                healthError != null -> healthError!!
                healthOk == true -> "연결됨"
                else -> "PC 브리지 응답을 확인해 주세요"
            }
            CheckLine("PC 브리지", bridgeLabel, s.bridgeConfigured && healthOk == true)
            val installedProviders = providers.orEmpty().filter { it.installed && it.enabled && it.loggedIn != false }
            val cliLabel = when {
                !s.bridgeConfigured -> "PC를 연결하면 확인돼요"
                probing -> "확인 중…"
                healthError != null -> "PC에 연결할 수 없어요"
                providers == null -> "로그인 상태를 확인하지 못했어요"
                installedProviders.isNotEmpty() -> "준비됨 · " + installedProviders.joinToString(", ") { it.name }
                else -> "PC에서 구독 CLI를 설치하고 로그인해 주세요"
            }
            CheckLine("PC 구독 CLI", cliLabel, installedProviders.isNotEmpty())
            Text(
                "요약은 PC가 켜져 있고 연결돼 있어야 해요. 모델을 내려받은 뒤에는 API 키 없이 이 기기에서 무료로 전사할 수 있어요.",
                style = Gt.type.supporting,
                modifier = Modifier.padding(top = GtSpace.xs),
            )
            if (onboarding) {
                Text("아래 전사 엔진에서 '이 기기에서 전사(무료)'가 선택됩니다.", style = Gt.type.supporting)
            }
        }
    }
    if (onboarding) GtCard(Modifier.fillMaxWidth(), selected = isZero, content = body) else SettingsCard(content = body)
}

@Composable
private fun CheckLine(label: String, value: String, ok: Boolean) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (ok) "✓" else "○", color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.padding(horizontal = 4.dp))
        Text(label, style = Gt.type.supporting, modifier = Modifier.weight(1f))
        Text(value, style = Gt.type.supporting)
    }
}

/** Settings > 전사 엔진 > 이 기기에서 전사(무료): model cards, downloads, progress, delete and charge-only option. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun OnDeviceModelPanel(s: AppSettings, messages: SnackbarHostState?, onboarding: Boolean = false) {
    val context = LocalContext.current
    val g = context.graph
    val repo = g.settings
    val scope = rememberCoroutineScope()
    val catalog = remember { g.sttCatalog }
    val flavor = BuildConfig.FLAVOR
    val states by g.sttModels.states.collectAsState()
    val visible = catalog.visibleModels(flavor)
    val korean = visible.filter { it.korean }
    val english = visible.filter { it.englishOnly }
    val selectedId = catalog.resolveModelId(s.sttOnDeviceModel, flavor)
    var showEnglish by rememberSaveable { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<SttModelSpec?>(null) }
    var speakerSheet by remember { mutableStateOf(false) }

    fun say(text: String) {
        scope.launch { messages?.showSnackbar(text) }
    }

    if (speakerSheet) {
        GtBottomSheet(onDismiss = { speakerSheet = false }, title = "화자 수") {
            listOf(0, 2, 3, 4, 5, 6).forEach { n ->
                GtListRow(
                    if (n == 0) "자동" else "${n}명",
                    trailing = { RadioButton(selected = s.diarizeSpeakers == n, onClick = null) },
                    onClick = {
                        speakerSheet = false
                        scope.launch { repo.setOnDeviceDiarizeSpeakers(n) }
                    },
                )
            }
        }
    }

    deleteTarget?.let { model ->
        GtConfirmDialog(
            "모델을 삭제할까요?",
            "${model.label} (${formatSize(model.installedBytes)})를 이 기기에서 삭제합니다. 필요하면 다시 내려받을 수 있어요.",
            "삭제",
            onConfirm = {
                deleteTarget = null
                scope.launch {
                    val error = withContext(Dispatchers.IO) {
                        runCatching { g.sttModels.delete(model.id) }.exceptionOrNull()?.message
                    }
                    if (error != null) say(error) else say("${model.label} 모델을 삭제했어요")
                }
            },
            onDismiss = { deleteTarget = null },
            destructive = true,
        )
    }

    fun stateOf(model: SttModelSpec): ModelState {
        val live = states[model.id]
        if (g.sttModels.isReady(model.id)) return ModelState.Ready
        if (live is ModelState.Ready) return ModelState.Absent
        return live ?: ModelState.Absent
    }

    @Composable fun card(model: SttModelSpec) {
        ModelCard(
            model = model,
            selected = model.id == selectedId,
            recommended = catalog.isDefaultModel(model.id, flavor),
            diarizeEnabled = s.diarizeEnabled,
            state = stateOf(model),
            onSelect = {
                if (model.id != selectedId) {
                    scope.launch {
                        repo.setSttOnDeviceModel(model.id)
                        say("${model.label} 모델을 선택했어요. 새 녹음부터 이 모델로 전사합니다.")
                    }
                }
            },
            onInstall = { g.sttModels.enqueueInstall(model.id) },
            onCancel = { g.sttModels.cancel(model.id) },
            onDelete = { deleteTarget = model },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
        Text(
            if (onboarding) "모델을 고르면 새 녹음부터 이 기기에서 자동으로 전사해요."
            else "처음 내려받을 때만 인터넷을 쓰고, 전사는 인터넷 없이 동작해요.",
            style = Gt.type.supporting,
        )
        Column(Modifier.settingsAnchor("이 기기의 전사 모델"), verticalArrangement = Arrangement.spacedBy(GtSpace.sm)) { korean.forEach { card(it) } }
        if (english.isNotEmpty()) {
            TextButton(onClick = { showEnglish = !showEnglish }, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                Text(if (showEnglish) "영어 전용 모델 접기" else "영어 전용 모델 ${english.size}개 보기")
            }
            if (showEnglish) {
                Text("한국어 녹음에는 쓰지 않아요.", style = Gt.type.supporting)
                english.forEach { card(it) }
            }
        }
        Spacer(Modifier.height(GtSpace.xs))
        SwitchLine("화자 분리", s.diarizeEnabled, { on -> scope.launch { repo.setOnDeviceDiarize(on) } }) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GtSpace.xs)) {
                    Text("화자 분리", style = Gt.type.body)
                    GtBadge("베타", Tone.WARNING)
                }
            }
        }
        if (s.diarizeEnabled) {
            GtListRow(
                "화자 수",
                Modifier.settingsAnchor("화자 수"),
                value = if (s.diarizeSpeakers == 0) "자동" else "${s.diarizeSpeakers}명",
                chevron = true,
                onClick = { speakerSheet = true },
            )
            SwitchLine("긴 녹음 화자 분리는 충전 중에만", s.diarizeChargeOnlyLong, { on -> scope.launch { repo.setDiarizeChargeOnlyLong(on) } }) {
                Column {
                    Text("긴 녹음 화자 분리는 충전 중에만", style = Gt.type.body)
                    Text("30분 이상 녹음은 글자 인식을 마친 뒤 충전기를 연결하면 화자를 나눕니다", style = Gt.type.supporting)
                }
            }
        }
        SwitchLine("충전 중에만 전사", s.onDeviceChargeOnly, { on -> scope.launch { repo.setOnDeviceChargeOnly(on) } }) {
            Text("충전 중에만 전사", style = Gt.type.body)
        }
        Text(
            "모델은 이 기기에만 저장됩니다.",
            style = Gt.type.supporting,
        )
    }
}

/** Text and switch that toggle together; [anchor] is the name search knows it by. */
@Composable
private fun SwitchLine(anchor: String, checked: Boolean, onChange: (Boolean) -> Unit, text: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().settingsAnchor(anchor).heightIn(min = GtSpace.touch).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(end = GtSpace.sm)) { text() }
        GtSwitch(checked, null)
    }
}

@Composable
private fun ModelCard(
    model: SttModelSpec,
    selected: Boolean,
    recommended: Boolean,
    diarizeEnabled: Boolean,
    state: ModelState,
    onSelect: () -> Unit,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val border = if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, io.github.stopthinkingman.kirok.ui.theme.GtShapes.container) else Modifier
    GtCard(Modifier.fillMaxWidth().then(border), selected = selected, onClick = onSelect) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            RadioButton(selected, onClick = null)
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GtSpace.xs)) {
                    Text(model.label, style = Gt.type.label)
                    if (model.korean) GtBadge("한국어", Tone.SUCCESS)
                    if (recommended) GtBadge("추천", Tone.INFO)
                    if (model.englishOnly) GtBadge("영어 전용", Tone.NEUTRAL)
                }
                Text(
                    "내려받기 ${formatSize(model.downloadBytes)} · 설치 ${formatSize(model.installedBytes)}",
                    style = Gt.type.supporting,
                )
                model.estimatedRtf?.let { rtf ->
                    val asrOnly = DiarizationRules.estimatedMinutesPerHour(rtf, false)
                    val total = DiarizationRules.estimatedMinutesPerHour(rtf, true)
                    val extra = (total - asrOnly).coerceAtLeast(1)
                    // Diarization runs after recognition for every model; without token timestamps speakers are
                    // assigned per VAD segment, so it is coarser.
                    val diarization = if (model.timestamps == "token") "화자 분리 베타" else "화자 분리 베타(구간 단위)"
                    val time = if (diarizeEnabled) {
                        "1시간 녹음 약 ${total}분 (전사 약 ${asrOnly}분 + 화자 분리 약 ${extra}분) · $diarization"
                    } else {
                        "1시간 녹음 약 ${asrOnly}분 · 화자 분리 꺼짐 (켜면 약 ${total}분) · $diarization"
                    }
                    Text(time, style = Gt.type.supporting)
                }
            }
        }
        if (model.slowWarning) {
            Text(
                "느림·발열: 1시간 녹음에 오래 걸리고 메모리를 많이 써요. 충전 중에 실행하는 것을 권장합니다.",
                color = MaterialTheme.colorScheme.error,
                style = Gt.type.supporting,
                modifier = Modifier.padding(top = GtSpace.xs),
            )
        }
        when (state) {
            ModelState.Ready -> {
                Row(Modifier.fillMaxWidth().padding(top = GtSpace.xs), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    GtBadge("준비됨", Tone.SUCCESS)
                    Row {
                        TextButton(onClick = onDelete) { Text("삭제") }
                    }
                }
            }
            is ModelState.Downloading -> {
                val fraction = if (state.total > 0) (state.downloaded.toFloat() / state.total).coerceIn(0f, 1f) else 0f
                Text(
                    "내려받는 중 ${formatSize(state.downloaded)} / ${formatSize(state.total)}",
                    style = Gt.type.supporting,
                    modifier = Modifier.padding(top = GtSpace.xs),
                )
                LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth().padding(vertical = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onCancel) { Text("취소") }
                }
            }
            ModelState.Queued, ModelState.Verifying, ModelState.Extracting, ModelState.WaitingWifi -> {
                Text(
                    when (state) {
                        ModelState.Queued -> "다운로드 준비 중…"
                        ModelState.Verifying -> "무결성(SHA-256) 확인 중…"
                        ModelState.Extracting -> "모델 압축을 안전하게 푸는 중…"
                        ModelState.WaitingWifi -> "Wi‑Fi 연결을 기다리는 중…"
                        else -> ""
                    },
                    style = Gt.type.supporting,
                    modifier = Modifier.padding(top = GtSpace.xs),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onCancel) { Text("취소") }
                }
            }
            is ModelState.Failed -> {
                Text("내려받지 못했어요: ${state.message}", color = MaterialTheme.colorScheme.error, style = Gt.type.supporting, modifier = Modifier.padding(top = GtSpace.xs))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onInstall) { Text("다시 시도") }
                }
            }
            ModelState.Absent -> {
                Row(Modifier.fillMaxWidth().padding(top = GtSpace.xs), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                    GtButton("내려받기", onInstall, variant = ButtonVariant.Secondary, size = io.github.stopthinkingman.kirok.ui.components.ButtonSize.Sm)
                }
            }
        }
    }
}

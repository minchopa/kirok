package io.github.stopthinkingman.kirok.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.onboarding.openUrl
import io.github.stopthinkingman.kirok.ui.theme.*
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object EngineCards {
    data class Card(val title: String, val badge: String, val cost: String, val speakers: String, val features: String,
                    val description: String, val target: String) {
        val facts get() = listOf(cost, speakers, features).joinToString(" · ")
    }
    val cards = mapOf(
        SttEngineId.AUTO to Card("자동 선택 (Gemini + MAI 2.5)", "자동",
            "약 $0.10~$0.19/시간", "2시간 이하 화자 분리", "용어 1,000개",
            "15분 이하·2시간 초과는 Gemini, 15분~2시간 회의는 MAI 2.5로 자동 전환해 화자 분리와 비용을 모두 잡습니다.",
            "Google, OpenRouter 및 Microsoft Azure 중 설정과 녹음 길이에 따라 선택된 서비스"),
        SttEngineId.GEMINI to Card("Gemini Transcribe 1", "기본 · 긴 녹음 추천",
            "약 $0.19/시간 · 최대 8시간", "15분 이하 화자 분리", "용어 1,000개",
            "긴 회의·강의를 통째로 안정적으로 전사할 때 추천", "Google"),
        SttEngineId.MAI_2_5 to Card("MAI-Transcribe 2.5", "가성비 · 회의 추천",
            "약 $0.10/시간 · 초고속 배치", "다인원 화자 분리", "용어 사전 1,000개",
            "저렴한 비용과 빠른 속도, 여러 명이 말하는 회의 전사에 강함 (OpenRouter/Azure 키 필요) · 최대 2시간. " +
                "긴 녹음은 나눠 보낼 수 있고, 나눈 부분의 화자를 서로 잇지 못하면 이 기기에서 나눕니다(모델 필요).",
            "OpenRouter와 Microsoft Azure 또는 Azure 직접 연결"),
        SttEngineId.LOCAL_COHERE to Card("Cohere Transcribe 2.0 Nano (PC 로컬)", "무료 · PC 브리지",
            "$0 무료 · 완전 로컬", "화자는 이 기기에서 구분(모델 필요)", "10ms 단어 타임스탬프",
            "API 키·요금 없이 내 PC(CPU/GPU)에서 직접 전사 (PC 브리지 로컬 전사 설정 필요, 메모·단독 강의 추천)", "내 PC 브리지"),
        SttEngineId.ON_DEVICE to Card("이 기기에서 전사(무료)", "무료 · 온디바이스",
            "$0 무료 · 인터넷 불필요", "화자 분리 베타", "모델 선택·내려받기",
            "API 키 없이 이 기기에서 모델을 골라 내려받아 직접 전사합니다. 요약은 PC가 있어야 합니다.", "이 기기 안"),
    )

    /** The PC sends words and times only; the speakers are found afterwards, here, when both conditions hold. */
    const val PC_SPEAKERS = "화자는 PC에서 나누지 않고, 전사가 끝난 뒤 이 기기에서 나눕니다. 요약은 이를 기다리지 않습니다. " +
        "화자 분리 모델을 받아 두고 설정 > 화자 · 음성 지문의 \"${io.github.stopthinkingman.kirok.network.stt.PHONE_SPEAKERS_SWITCH}\"가 켜져 있어야 해요."

    fun consentText(id: SttEngineId): String =
        if (id == SttEngineId.LOCAL_COHERE) "녹음 오디오를 본인 PC의 브리지로 보내 PC에서 전사합니다. 외부 AI 서비스로는 보내지 않고 용어집도 보내지 않습니다. " +
            "전사가 끝나면 PC에 보낸 오디오를 지우도록 요청합니다."
        else "전송 대상은 ${cards.getValue(id).target}입니다. 오디오와 지원되는 용어를 보내며 데이터 보관은 제공자 정책을 따릅니다."

    private fun hourlyUsd(microsPerMinute: Long): String =
        String.format(Locale.US, "$%.2f", (microsPerMinute * 60.0) / 1_000_000.0)

    private fun diarizeLabel(diarizeMaxMs: Long?): String = when {
        diarizeMaxMs == null -> "화자 분리 지원"
        diarizeMaxMs >= 3_600_000L -> "${diarizeMaxMs / 3_600_000L}시간 이하 화자 분리"
        else -> "${diarizeMaxMs / 60_000L}분 이하 화자 분리"
    }

    fun localModelLabel(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return "Cohere Transcribe 2.0 Nano"
        val lower = trimmed.lowercase(Locale.US)
        if (lower == "cohere-transcribe-2.0-nano" || lower == "coherelabs/cohere-transcribe-2.0-nano") {
            return "Cohere Transcribe 2.0 Nano"
        }
        return trimmed
    }

    fun cardFor(id: SttEngineId, s: AppSettings): Card {
        val base = cards.getValue(id)
        return when (id) {
            SttEngineId.GEMINI -> {
                val m = s.resolvedGeminiModel
                base.copy(
                    title = m.displayLabel,
                    cost = "약 ${hourlyUsd(m.microsPerMinute)}/시간 · 최대 8시간",
                    speakers = diarizeLabel(m.diarizeMaxMs),
                )
            }
            SttEngineId.MAI_2_5 -> {
                val m = s.resolvedMaiModel
                base.copy(
                    title = m.displayLabel,
                    cost = "약 ${hourlyUsd(m.microsPerMinute)}/시간 · 초고속 배치",
                )
            }
            else -> base
        }
    }
}

@Composable
internal fun EnginePanel(s: AppSettings, onboarding: Boolean = false, messages: SnackbarHostState? = null) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<SttEngineId?>(null) }
    var guideSheet by remember { mutableStateOf<ApiKeyGuides.ProviderGuide?>(null) }
    var localGuideOpen by remember { mutableStateOf(false) }
    guideSheet?.let { guide ->
        ApiKeyGuideSheet(provider = guide, onDismiss = { guideSheet = null })
    }
    if (localGuideOpen) {
        LocalSttGuideSheet(onDismiss = { localGuideOpen = false })
    }
    fun select(id: SttEngineId) {
        scope.launch {
            repo.selectEngine(id)
            if (s.sttEngine != id) messages?.showSnackbar("새로 시작하는 전사부터 적용돼요. 진행 중인 녹음은 그대로 끝나요.")
        }
    }
    pending?.let { id ->
        GtConfirmDialog("녹음 전송에 동의하시나요?",
            EngineCards.consentText(id),
            "동의하고 선택", { select(id); pending = null }, { pending = null }, icon = GtIcons.graphicEq, destructive = false)
    }
    fun choose(id: SttEngineId) { if (s.engineConsented(id)) select(id) else pending = id }
    if (onboarding) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            ZeroCostModeCard(s, messages, onboarding)
            EngineCards.cards.keys.forEach { id ->
                val card = EngineCards.cardFor(id, s)
                GtRadioCard(card.title, card.badge, card.cost, card.speakers, card.features, card.description, s.sttEngine == id) { choose(id) }
            }
        }
        Spacer(Modifier.height(GtSpace.md))
        EngineOptions(s, onboarding, messages, { guideSheet = it }) { localGuideOpen = true }
        return
    }
    Box(Modifier.padding(top = GtSpace.xs).settingsAnchor("API 비용 0원 모드")) { ZeroCostModeCard(s, messages) }
    SettingsGroup(Modifier.selectableGroup(), header = "전사 엔진") {
        EngineCards.cards.keys.forEach { id ->
            val card = EngineCards.cardFor(id, s)
            SettingsChoiceRow(card.title, s.sttEngine == id, details = {
                Text(card.badge, style = SettingsType.secondary.copy(fontWeight = GtType.W600), color = Gt.colors.grouped.link)
                Text(card.facts, style = SettingsType.secondary, color = Gt.colors.textPrimary)
                Text(card.description, style = SettingsType.secondary, color = Gt.colors.grouped.header)
            }) { choose(id) }
        }
    }
    SettingsCard(header = "엔진 설정") { EngineOptions(s, false, messages, { guideSheet = it }) { localGuideOpen = true } }
}

/** What the chosen engine needs: keys, models, connection. */
@Composable
private fun EngineOptions(s: AppSettings, onboarding: Boolean, messages: SnackbarHostState?, showGuide: (ApiKeyGuides.ProviderGuide?) -> Unit, showLocalGuide: () -> Unit) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val scope = rememberCoroutineScope()
    val auto = s.sttEngine == SttEngineId.AUTO
    if (auto) {
        Row(Modifier.fillMaxWidth().settingsAnchor("15분 이하도 비용 우선(MAI 2.5)").heightIn(min = GtSpace.touch)
            .toggleable(s.sttPreferCost, role = Role.Switch) { scope.launch { repo.setSttPreferCost(it) } },
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("15분 이하도 비용 우선(MAI 2.5)", Modifier.weight(1f))
            GtSwitch(s.sttPreferCost, null)
        }
        Text("키가 하나만 있으면 해당 엔진만 사용합니다.", style = Gt.type.supporting)
    }
    if (auto || (s.sttEngine == SttEngineId.GEMINI && !onboarding)) {
        Box(Modifier.settingsAnchor("Gemini API 키")) {
            SecretField("Gemini API 키", s.geminiApiKey) { scope.launch { repo.setGeminiApiKey(it) } }
        }
        TextButton({ showGuide(ApiKeyGuides.byId("gemini")) }) { Text("Gemini 키 발급 안내") }
    }
    if (auto || s.sttEngine == SttEngineId.MAI_2_5) {
        GtSegmented(listOf("OpenRouter", "Azure Foundry"), s.maiProvider.ordinal, {
            scope.launch { repo.setMaiProvider(MaiProvider.entries[it]) }
        }, Modifier.settingsAnchor("MAI 연결과 키"))
        key(s.maiProvider) {
            val azure = s.maiProvider == MaiProvider.AZURE
            val saved = if (azure) s.azureSpeechKey else s.openRouterKey
            var value by rememberSecretDraft("mai-key-${s.maiProvider.name}", saved)
            var endpoint by rememberSecretDraft("azure-endpoint", s.azureEndpoint)
            if (azure) GtTextField(endpoint, { endpoint = it.trim() }, Modifier.fillMaxWidth(),
                label = "리소스 엔드포인트", placeholder = "https://이름.cognitiveservices.azure.com")
            OutlinedTextField(value, { value = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(if (azure) "Speech 리소스 키" else "OpenRouter API 키") },
                visualTransformation = PasswordVisualTransformation())
            Text(if (azure) "Azure 구독으로 지원 리전에 Speech 리소스를 만들고 키와 엔드포인트를 복사하세요. 지원 리전은 키 발급 안내에 있습니다."
                else "OpenRouter에서 키를 만들고 크레딧을 충전하세요.", style = Gt.type.supporting)
            val valid = value.isEmpty() || (value.length >= 8 && value.all { it.code in 33..126 } && (!azure || validAzureEndpoint(endpoint)))
            if (!valid) Text("키 형식과 HTTPS 리소스 주소를 확인해 주세요.", color = MaterialTheme.colorScheme.error)
            Row {
                TextButton({ showGuide(ApiKeyGuides.forMaiProvider(s.maiProvider)) }) { Text("키 발급 안내") }
                TextButton({ scope.launch { repo.setMaiKey(s.maiProvider, value, endpoint) } },
                    enabled = valid && (value != saved || azure && endpoint != s.azureEndpoint)) { Text("저장") }
            }
        }
    }
    if (!onboarding && s.sttEngine != SttEngineId.LOCAL_COHERE && s.sttEngine != SttEngineId.ON_DEVICE) {
        Spacer(Modifier.height(GtSpace.sm))
        ModelAdvancedSection(s, messages)
    }
    if (s.sttEngine == SttEngineId.ON_DEVICE) {
        Spacer(Modifier.height(GtSpace.sm))
        OnDeviceModelPanel(s, messages, onboarding)
    }
    if (s.sttEngine == SttEngineId.LOCAL_COHERE) {
        val ready = s.bridgeConfigured && s.bridgeCapabilities.transcribe
        val modelLabel = EngineCards.localModelLabel(s.bridgeCapabilities.transcribeEngine)
        GtBadge(when {
            !s.bridgeConfigured -> "PC 브리지 미연결"
            ready -> "준비됨 · $modelLabel"
            else -> "PC에서 로컬 전사가 꺼져 있어요"
        }, if (ready) Tone.SUCCESS else Tone.WARNING)
        Text(
            "Cohere Transcribe 2.0 Nano (PC 로컬)은 API 키 없이 내 PC에서 10ms 단어 타임스탬프로 전사합니다. 용어집은 적용되지 않아요. " + EngineCards.PC_SPEAKERS,
            style = Gt.type.supporting,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(GtSpace.xs)) {
            if (s.bridgeConfigured) TextButton({
                scope.launch {
                    try {
                        val health = context.graph.bridgeProbe(s.bridgeUrl, s.bridgeToken).health()
                        repo.setBridgeCapabilities(s, health.capabilities)
                        messages?.showSnackbar(
                            if (health.capabilities.transcribe) "PC 로컬 전사(${EngineCards.localModelLabel(health.capabilities.transcribeEngine)})가 준비됐어요."
                            else "PC 브리지는 연결됐지만 로컬 전사가 꺼져 있어요.",
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) {
                        repo.setBridgeCapabilities(s, s.bridgeCapabilities.copy(transcribe = false))
                        messages?.showSnackbar("PC 브리지에 연결할 수 없어요. PC와 Tailscale 연결을 확인해 주세요.")
                    }
                }
            }) { Text("연결 다시 확인") }
            TextButton({ showLocalGuide() }) { Text("PC 로컬 전사 안내") }
        }
        if (!onboarding && !s.bridgeConfigured) io.github.stopthinkingman.kirok.ui.common.BridgeConnectSection(s.bridgeUrl, s.bridgeToken)
    }
}

@Composable
private fun ModelAdvancedSection(s: AppSettings, messages: SnackbarHostState?) {
    val context = LocalContext.current
    val repo = context.graph.settings
    val scope = rememberCoroutineScope()
    val hasOverride = s.geminiModelOverride.isNotBlank() || s.maiModelOverride.isNotBlank()
    var expanded by rememberSaveable { mutableStateOf(hasOverride) }
    var refreshing by remember { mutableStateOf(false) }
    val activeSummary = when (s.sttEngine) {
        SttEngineId.GEMINI -> s.resolvedGeminiModel.id
        SttEngineId.MAI_2_5 -> s.resolvedMaiModel.id
        else -> "${s.resolvedGeminiModel.id} · ${s.resolvedMaiModel.id}"
    }

    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.settingsAnchor("고급 · 모델 설정"), contentPadding = PaddingValues(0.dp)) {
        Text(if (expanded) "고급 · 모델 설정 접기" else "고급 · 모델 설정 ($activeSummary)")
    }
    if (!expanded) return

    Column(verticalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val fetchedText = if (s.modelCatalogFetchedMs > 0) {
                val fmt = SimpleDateFormat("yyyy.MM.dd HH:mm", Locale.KOREA)
                "모델 목록 확인 · ${fmt.format(Date(s.modelCatalogFetchedMs))}"
            } else {
                "기본 내장 모델 목록 사용 중"
            }
            Text(fetchedText, style = Gt.type.supporting, modifier = Modifier.weight(1f))
            TextButton(
                enabled = !refreshing,
                onClick = {
                    scope.launch {
                        refreshing = true
                        val ok = context.graph.refreshModelCatalog(force = true)
                        refreshing = false
                        messages?.showSnackbar(if (ok) "최신 모델 목록을 반영했어요." else "모델 목록을 불러오지 못했어요.")
                    }
                },
            ) {
                Text(if (refreshing) "확인 중..." else "목록 새로고침")
            }
        }
        val auto = s.sttEngine == SttEngineId.AUTO
        if (auto || s.sttEngine == SttEngineId.GEMINI) {
            ModelOverrideEditor(
                title = "Gemini 모델 ID",
                catalog = s.modelCatalog.gemini,
                saved = s.geminiModelOverride,
                onSave = {
                    scope.launch {
                        repo.setGeminiModelOverride(it)
                        messages?.showSnackbar(if (it.isBlank()) "Gemini 기본 모델로 복원했어요." else "Gemini 모델을 ${it.trim()}(으)로 설정했어요.")
                    }
                },
            )
        }
        if (auto || s.sttEngine == SttEngineId.MAI_2_5) {
            ModelOverrideEditor(
                title = "MAI 모델 ID",
                catalog = s.modelCatalog.mai,
                saved = s.maiModelOverride,
                onSave = {
                    scope.launch {
                        repo.setMaiModelOverride(it)
                        messages?.showSnackbar(if (it.isBlank()) "MAI 기본 모델로 복원했어요." else "MAI 모델을 ${it.trim()}(으)로 설정했어요.")
                    }
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelOverrideEditor(
    title: String,
    catalog: EngineCatalog,
    saved: String,
    onSave: (String) -> Unit,
) {
    var input by rememberSaveable(saved) { mutableStateOf(saved) }
    val trimmed = input.trim()
    val valid = trimmed.isEmpty() || ModelCatalog.validModelId(trimmed)

    if (catalog.models.size > 1) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(GtSpace.xs)) {
            FilterChip(
                selected = saved.isBlank(),
                onClick = { onSave("") },
                label = { Text("기본값 (${catalog.defaultModel})") },
            )
            catalog.models.forEach { m ->
                FilterChip(
                    selected = saved == m.id,
                    onClick = { onSave(m.id) },
                    label = { Text(m.displayLabel) },
                )
            }
        }
    }
    GtTextField(
        value = input,
        onValueChange = { input = it },
        modifier = Modifier.fillMaxWidth(),
        label = title,
        placeholder = "비워두면 기본값 (${catalog.defaultModel})",
    )
    if (!valid) {
        Text("영문·숫자·._:/- 만 입력할 수 있어요.", color = MaterialTheme.colorScheme.error, style = Gt.type.supporting)
    }
    Row {
        TextButton(
            onClick = { onSave(trimmed) },
            enabled = valid && trimmed != saved,
        ) { Text("저장") }
        if (saved.isNotBlank()) {
            TextButton(onClick = { onSave("") }) { Text("기본값 복원") }
        }
    }
}

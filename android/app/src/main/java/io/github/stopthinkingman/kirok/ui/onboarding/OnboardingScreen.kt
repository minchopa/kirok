package io.github.stopthinkingman.kirok.ui.onboarding

import android.Manifest
import android.content.Context
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.ui.settings.EnginePanel
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.stopthinkingman.kirok.R
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.report.ReportSending
import io.github.stopthinkingman.kirok.ui.common.BridgeConnectSection
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBanner
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtCard
import io.github.stopthinkingman.kirok.ui.components.GtTextField
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.ui.report.ReportConsentButton
import io.github.stopthinkingman.kirok.ui.report.ReportConsentDetails
import io.github.stopthinkingman.kirok.ui.report.ReportConsentText
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.launch

/** [developer]: what the developer receives, which differs between the editions. */
fun consentText(developer: String) =
    "Kirok은 휴대폰의 녹음 파일을 자동으로 전사·정리합니다.\n\n" +
        "• '이 기기에서 전사(무료)' 선택 시 녹음 오디오는 이 기기 안에서만 전사되며 밖으로 전송되지 않습니다. 전사 모델 파일만 처음 한 번 내려받습니다.\n" +
        "• Gemini 선택 시 녹음 오디오는 전사를 위해 사용자 본인의 Google Gemini API 키로 Google에 전송됩니다. 전사가 끝나면 업로드한 원격 파일은 즉시 삭제를 요청합니다.\n" +
        "• MAI 선택 시 오디오와 용어는 OpenRouter와 Microsoft Azure 또는 Azure로 직접 전송되며 보관은 제공자 정책을 따릅니다.\n" +
        "• Cohere Transcribe 2.0 Nano (PC 로컬) 선택 시 오디오는 본인 PC 브리지로 전송됩니다.\n" +
        "• 전사 텍스트는 정리(요약)를 위해 사용자가 직접 연결한 본인 PC 브리지로 전송됩니다. PC 브리지를 연결하지 않으면 전송되지 않습니다.\n" +
        "• 원본 녹음·전사문·요약은 이 기기에만 저장됩니다. $developer\n" +
        "• 통화 녹음에는 상대방의 음성이 포함됩니다. 관련 법령과 상대방의 동의 여부를 확인해 주세요.\n" +
        "• Gemini 무료 등급은 입력 데이터가 Google 제품 개선에 사용될 수 있으므로 유료 등급 키 사용을 권장합니다.\n\n" +
        "동의는 설정에서 언제든 철회할 수 있으며, 철회하면 자동 처리가 중단됩니다."

internal enum class OnboardingStep {
    CONSENT, REPORTS, PERMISSIONS, ENGINE, VOICE, BRIDGE;

    companion object {
        /** [reports]: this build can send error reports. */
        fun shown(reports: Boolean) = entries.filter { it != REPORTS || reports }
    }
}

/** Pages of the onboarding flow (RELEASE_PLAN §2.2). The key tutorial is three pages under one progress step. */
internal enum class OnboardingPage(val step: OnboardingStep) {
    CONSENT(OnboardingStep.CONSENT), REPORTS(OnboardingStep.REPORTS), PERMISSIONS(OnboardingStep.PERMISSIONS),
    ENGINE(OnboardingStep.ENGINE), KEY_WHY(OnboardingStep.ENGINE), KEY_GET(OnboardingStep.ENGINE), KEY_PASTE(OnboardingStep.ENGINE),
    VOICE(OnboardingStep.VOICE), BRIDGE(OnboardingStep.BRIDGE), RESTORE(OnboardingStep.BRIDGE);

    fun back(gemini: Boolean, reports: Boolean): OnboardingPage = when {
        this == VOICE && !gemini -> ENGINE
        this == PERMISSIONS && !reports -> CONSENT
        else -> entries[ordinal - 1]
    }
}

/** Opens a URL in the browser; false when no app can handle it. */
fun openUrl(context: Context, url: String): Boolean = runCatching {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}.isSuccess

@Composable
fun OnboardingScreen(settings: AppSettings) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var page by rememberSaveable { mutableStateOf(if (settings.consentGiven) OnboardingPage.PERMISSIONS else OnboardingPage.CONSENT) }
    val steps = OnboardingStep.shown(ReportSending.offered)
    val at = steps.indexOf(page.step) + 1
    val title = when (page.step) {
        OnboardingStep.CONSENT -> stringResource(R.string.ob_step_consent)
        OnboardingStep.REPORTS -> ReportConsentText.STEP
        OnboardingStep.PERMISSIONS -> stringResource(R.string.ob_step_permissions)
        OnboardingStep.ENGINE -> stringResource(R.string.ob_step_key)
        OnboardingStep.VOICE -> stringResource(R.string.ob_step_voice)
        OnboardingStep.BRIDGE -> stringResource(R.string.ob_step_bridge)
    }

    // One for each page: the next one starts at its top, and the same one stays where it was after folding or turning.
    val scroll = rememberSaveable(page, saver = ScrollState.Saver) { ScrollState(0) }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().gtContentWidth().padding(16.dp).verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.ob_progress, at, steps.size), style = MaterialTheme.typography.labelLarge)
            LinearProgressIndicator(progress = { at.toFloat() / steps.size }, modifier = Modifier.fillMaxWidth())
            Text(title, style = Gt.type.h2)
            Spacer(Modifier.padding(4.dp))
            when (page) {
                OnboardingPage.CONSENT -> ConsentStep(onAgree = { scope.launch { context.graph.settings.setConsent(true); page = if (ReportSending.offered) OnboardingPage.REPORTS else OnboardingPage.PERMISSIONS } })
                OnboardingPage.REPORTS -> ReportStep(settings.errorReportEnabled, onNext = { page = OnboardingPage.PERMISSIONS })
                OnboardingPage.PERMISSIONS -> PermissionStep(onNext = { page = OnboardingPage.ENGINE })
                OnboardingPage.ENGINE -> {
                    EnginePanel(settings, onboarding = true)
                    GtButton("다음", {
                        page = if (settings.sttEngine == SttEngineId.GEMINI) OnboardingPage.KEY_WHY else OnboardingPage.VOICE
                    }, Modifier.fillMaxWidth(), enabled = settings.engineConsented(settings.sttEngine) &&
                        (settings.sttEngine !in setOf(SttEngineId.MAI_2_5, SttEngineId.AUTO) || settings.transcribeNotReadyReason == null))
                }
                OnboardingPage.KEY_WHY -> KeyWhyStep(onHowTo = { page = OnboardingPage.KEY_GET }, onHaveKey = { page = OnboardingPage.KEY_PASTE })
                OnboardingPage.KEY_GET -> KeyGetStep(onNext = { page = OnboardingPage.KEY_PASTE })
                OnboardingPage.KEY_PASTE -> KeyPasteStep(settings.geminiApiKey, onSaved = { key ->
                    scope.launch { context.graph.settings.setGeminiApiKey(key); page = OnboardingPage.VOICE }
                })
                OnboardingPage.VOICE -> VoiceStep(settings.voiceIdEnabled, onNext = { page = OnboardingPage.BRIDGE })
                OnboardingPage.BRIDGE -> BridgeStep(settings, onFinish = { page = OnboardingPage.RESTORE })
                OnboardingPage.RESTORE -> io.github.stopthinkingman.kirok.ui.backup.OnboardingRestoreStep(settings, onFinish = {
                    scope.launch {
                        context.graph.settings.setOnboardingDone(true)
                        WorkScheduler.scheduleBackground(context)
                        WorkScheduler.scanNow(context)
                    }
                })
            }
            if (page != OnboardingPage.CONSENT) TextButton(onClick = { page = page.back(gemini = settings.sttEngine == SttEngineId.GEMINI, reports = ReportSending.offered) }) { Text(stringResource(R.string.ob_back)) }
        }
    }
}

@Composable
private fun ConsentStep(onAgree: () -> Unit) {
    var checked by remember { mutableStateOf(false) }
    GtBanner(stringResource(R.string.ob_consent_summary), tone = Tone.INFO, icon = GtIcons.shield)
    GtCard { Text(consentText(stringResource(R.string.ob_consent_developer))) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, { checked = it })
        Text(stringResource(R.string.ob_consent_check))
    }
    GtButton(stringResource(R.string.ob_consent_agree), onAgree, Modifier.fillMaxWidth(), enabled = checked)
}

@Composable
private fun PermissionStep(onNext: () -> Unit) {
    val context = LocalContext.current
    fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    var audio by remember { mutableStateOf(granted(Manifest.permission.READ_MEDIA_AUDIO)) }
    var notif by remember { mutableStateOf(granted(Manifest.permission.POST_NOTIFICATIONS)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        audio = granted(Manifest.permission.READ_MEDIA_AUDIO)
        notif = granted(Manifest.permission.POST_NOTIFICATIONS)
    }
    Text(stringResource(R.string.ob_perm_body))
    Text((if (audio) "✓ " else "○ ") + stringResource(R.string.ob_perm_audio))
    Text((if (notif) "✓ " else "○ ") + stringResource(R.string.ob_perm_notif))
    if (audio && notif) {
        GtButton(stringResource(R.string.ob_next), onNext, Modifier.fillMaxWidth())
    } else {
        GtButton(stringResource(R.string.ob_perm_grant), {
            launcher.launch(arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
        }, Modifier.fillMaxWidth())
        // Play policy: refusing a permission must never lock the user out of the app.
        GtButton(
            if (audio) stringResource(R.string.ob_next) else stringResource(R.string.ob_perm_skip), onNext,
            Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary,
        )
        if (!audio) Text(stringResource(R.string.ob_perm_skip_note), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun KeyWhyStep(onHowTo: () -> Unit, onHaveKey: () -> Unit) {
    Text(stringResource(R.string.ob_key_why_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.ob_key_why_body))
    GtButton(stringResource(R.string.ob_key_how_button), onHowTo, Modifier.fillMaxWidth())
    GtButton(stringResource(R.string.ob_key_have), onHaveKey, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
}

@Composable
private fun KeyGetStep(onNext: () -> Unit) {
    val context = LocalContext.current
    // Set only when the browser was actually opened, so the first resume (already resumed on entry) does not skip this page.
    var studioOpened by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        if (studioOpened) { studioOpened = false; onNext() }
        onPauseOrDispose { }
    }
    Text(stringResource(R.string.ob_key_get_title), style = MaterialTheme.typography.titleMedium)
    GtCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(R.string.ob_key_get_1, R.string.ob_key_get_2, R.string.ob_key_get_3).forEachIndexed { i, res ->
                Text("${i + 1}. " + stringResource(res))
            }
        }
    }
    val noBrowser = stringResource(R.string.ob_key_no_browser)
    GtButton(stringResource(R.string.ob_key_open_studio), {
        if (openUrl(context, KeyRules.AI_STUDIO_URL)) studioOpened = true
        else Toast.makeText(context, noBrowser, Toast.LENGTH_LONG).show()
    }, Modifier.fillMaxWidth())
    GtButton(stringResource(R.string.ob_key_got_it), onNext, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
}

@Composable
private fun KeyPasteStep(initial: String, onSaved: (String) -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    // Plain remember: the key must never end up in the saved-instance-state bundle.
    var key by remember { mutableStateOf(initial) }
    var visible by rememberSaveable { mutableStateOf(false) }
    var costOpen by rememberSaveable { mutableStateOf(false) }
    val empty = stringResource(R.string.ob_key_clipboard_empty)
    Text(stringResource(R.string.ob_key_paste_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.ob_key_paste_body), style = MaterialTheme.typography.bodySmall)
    val unusual = KeyRules.looksUnusual(key)
    GtTextField(
        key, { key = it }, Modifier.fillMaxWidth(), label = stringResource(R.string.ob_key_field),
        isError = unusual, supporting = if (unusual) stringResource(R.string.ob_key_unusual) else null,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // The clipboard is read only on this explicit tap.
        GtButton(stringResource(R.string.ob_key_paste), {
            val text = clipboard.getText()?.text?.let(KeyRules::clean).orEmpty()
            if (text.isEmpty()) Toast.makeText(context, empty, Toast.LENGTH_SHORT).show() else key = text
        }, variant = ButtonVariant.Secondary, leadingIcon = GtIcons.copy)
        GtButton(
            stringResource(if (visible) R.string.ob_key_hide else R.string.ob_key_show), { visible = !visible },
            variant = ButtonVariant.Ghost,
        )
    }
    TextButton(onClick = { costOpen = !costOpen }) { Text((if (costOpen) "▾ " else "▸ ") + stringResource(R.string.ob_key_cost_title)) }
    if (costOpen) Text(stringResource(R.string.ob_key_cost_body), style = MaterialTheme.typography.bodySmall)
    io.github.stopthinkingman.kirok.ui.common.SpeakerModelRow()
    GtButton(stringResource(R.string.ob_key_save), { onSaved(key.trim()) }, Modifier.fillMaxWidth(), enabled = key.isNotBlank())
}

/** Optional. "나중에" writes nothing: the switch stays as it never was set, and the start checklist offers it again. */
@Composable
private fun VoiceStep(enabled: Boolean, onNext: () -> Unit) {
    Text(stringResource(R.string.ob_voice_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.ob_voice_body))
    if (enabled) {
        GtBanner(stringResource(R.string.ob_voice_on), tone = Tone.SUCCESS, icon = GtIcons.checkCircle)
        GtButton(stringResource(R.string.ob_next), onNext, Modifier.fillMaxWidth())
        return
    }
    GtCard { io.github.stopthinkingman.kirok.ui.voice.VoiceConsentText() }
    io.github.stopthinkingman.kirok.ui.voice.VoiceConsentButton(onNext)
    GtButton(stringResource(R.string.ob_voice_later), onNext, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
    Text(stringResource(R.string.ob_voice_later_note), style = MaterialTheme.typography.bodySmall)
}

/** Optional and apart from the consent the app needs: nothing is chosen beforehand, and going on without it is the main button. */
@Composable
private fun ReportStep(enabled: Boolean, onNext: () -> Unit) {
    Text(ReportConsentText.STEP_TITLE, style = MaterialTheme.typography.titleMedium)
    if (enabled) {
        GtBanner(stringResource(R.string.ob_voice_on), tone = Tone.SUCCESS, icon = GtIcons.checkCircle)
        GtButton(stringResource(R.string.ob_next), onNext, Modifier.fillMaxWidth())
        return
    }
    GtCard { ReportConsentDetails() }
    GtButton(ReportConsentText.STEP_SKIP, onNext, Modifier.fillMaxWidth())
    ReportConsentButton(ButtonVariant.Secondary, onNext)
    Text(ReportConsentText.STEP_NOTE, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun BridgeStep(settings: AppSettings, onFinish: () -> Unit) {
    Text(if (settings.sttEngine == SttEngineId.LOCAL_COHERE) "PC 로컬 전사를 위해 PC를 연결하세요" else stringResource(R.string.ob_bridge_title), style = MaterialTheme.typography.titleMedium)
    if (settings.sttEngine == SttEngineId.LOCAL_COHERE) Text("PC 브리지에서 Cohere Transcribe 2.0 Nano (PC 로컬) 전사를 켜야 해요.")
    else Text(stringResource(R.string.ob_bridge_body))
    if (!settings.bridgeConfigured) {
        GtButton(stringResource(R.string.ob_bridge_later), onFinish, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
        Text(stringResource(R.string.ob_bridge_later_note), style = MaterialTheme.typography.bodySmall)
    }
    BridgeConnectSection(settings.bridgeUrl, settings.bridgeToken)
    GtButton(stringResource(R.string.ob_finish), onFinish, Modifier.fillMaxWidth())
}

package io.github.stopthinkingman.kirok.ui.voice

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.settings.VoiceEnrollSheet
import io.github.stopthinkingman.kirok.ui.settings.voiceLabel
import io.github.stopthinkingman.kirok.voice.VoiceModels
import io.github.stopthinkingman.kirok.voice.installing

/** "내 목소리 등록" from wherever it starts: consent, model, recording. */
object SelfVoice {
    enum class Step { CONSENT, MODEL, RECORD }

    fun step(enabled: Boolean, modelReady: Boolean): Step = when {
        !enabled -> Step.CONSENT
        !modelReady -> Step.MODEL
        else -> Step.RECORD
    }

    /** What is told when the user leaves at [step]: what is done and how to go on. */
    fun stoppedAt(step: Step, model: ModelState?): String = when (step) {
        Step.CONSENT -> "음성 지문을 켜지 않아 내 목소리를 등록하지 않았습니다"
        Step.MODEL -> if (model.installing()) "음성 지문은 켰고 모델을 받고 있습니다. 다 받으면 ‘내 목소리 등록’을 다시 눌러 주세요"
        else "음성 지문은 켰지만 모델을 받지 못했습니다. ‘내 목소리 등록’을 다시 눌러 주세요"
        Step.RECORD -> "내 목소리는 아직 등록하지 않았습니다. ‘내 목소리 등록’에서 녹음하면 됩니다"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelfVoiceFlow(settings: AppSettings, onEnd: (message: String) -> Unit) {
    val g = LocalContext.current.graph
    val spec = VoiceModels.byId(settings.voiceModelId) ?: VoiceModels.default
    val model by remember(spec.id) { g.voiceModels.observe(spec) }.collectAsState(initial = null)
    var agreed by rememberSaveable { mutableStateOf(false) }
    when (val step = SelfVoice.step(settings.voiceIdEnabled, model == ModelState.Ready || g.voiceModels.isReady(spec))) {
        // Agreed: the switch follows in a moment, and with it the next step.
        SelfVoice.Step.CONSENT -> if (!agreed) VoiceConsentSheet { ok -> if (ok) agreed = true else onEnd(SelfVoice.stoppedAt(step, model)) }
        SelfVoice.Step.MODEL -> {
            LaunchedEffect(spec.id) { if (!g.voiceModels.prepare(spec) && !g.voiceModels.installing(spec)) g.voiceModels.install(spec) }
            val m = model
            GtBottomSheet({ onEnd(SelfVoice.stoppedAt(step, m)) }, "음성 모델을 받는 중", actions = {
                if (m is ModelState.Failed) GtButton("다시 받기", { g.voiceModels.install(spec) }, Modifier.fillMaxWidth())
                GtButton("나중에", { onEnd(SelfVoice.stoppedAt(step, m)) }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
            }) {
                Text("다 받으면 바로 녹음으로 넘어갑니다.", style = MaterialTheme.typography.bodyMedium)
                val got = m as? ModelState.Downloading
                Text(
                    if (got != null) "${got.downloaded / 1_048_576} / ${got.total / 1_048_576} MB" else m.voiceLabel(),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (m is ModelState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (got != null && got.total > 0) LinearProgressIndicator({ (got.downloaded.toFloat() / got.total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
            }
        }
        SelfVoice.Step.RECORD -> {
            var done by remember { mutableStateOf<String?>(null) }
            VoiceEnrollSheet(spec, onDismiss = { onEnd(done ?: SelfVoice.stoppedAt(step, model)) }, onDone = { done = it })
        }
    }
}

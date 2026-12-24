package io.github.stopthinkingman.kirok.ui.voice

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.voice.VoiceModels

/**
 * The consent to voice fingerprints. Every way to turn them on shows [VoiceConsentText] and ends in [agree]: nothing else
 * in the app may turn them on (VoiceConsentPathTest reads the sources for it).
 */
object VoiceConsent {
    const val TITLE = "음성 지문을 켤까요?"
    /** For who turned fingerprints on before the app added voices on its own: the same text, before that part goes on. */
    const val AUTO_TITLE = "목소리를 자동으로 보강할까요?"

    fun text(modelMb: Long): String =
        "켜 두면 화자가 나뉜 녹음마다(통화 포함) 목소리를 비교하는 음성 지문(생체 정보 성격의 값)을 만들어 이 기기에 저장합니다. " +
            "전사·요약 서버로는 보내지 않습니다. 백업에 포함하면 등록된 목소리가 백업에도 저장됩니다.\n\n" +
            "끄면 이 기기의 음성 지문이 모두 지워집니다. 등록된 목소리를 삭제하면 그 목소리의 샘플이 지워지고, " +
            "녹음별 음성 지문은 녹음을 삭제하거나 기능을 끌 때 지워집니다.\n\n" +
            "마이크 녹음에서 확실하게 일치한 목소리는 자동으로 보강하며, 통화 녹음은 자동 보강하지 않습니다. " +
            "모델은 필요할 때만 내려받습니다(약 $modelMb MB)."
}

private fun agree(g: AppGraph) = g.voiceLearner.turnOnInBackground()

@Composable
fun VoiceConsentText() {
    val settings by LocalContext.current.graph.settings.settings.collectAsState(AppSettings())
    val spec = VoiceModels.byId(settings.voiceModelId) ?: VoiceModels.default
    Text(VoiceConsent.text(spec.sizeBytes / 1_048_576), style = Gt.type.supporting, color = Gt.colors.textSecondary)
}

/** "켜기" under a visible [VoiceConsentText]. */
@Composable
fun VoiceConsentButton(onAgreed: () -> Unit) {
    val g = LocalContext.current.graph
    GtButton("켜기", { agree(g); onAgreed() }, Modifier.fillMaxWidth())
}

/** The same question for a tap on "켜기" anywhere else. A sheet: the text scrolls when it does not fit. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceConsentSheet(title: String = VoiceConsent.TITLE, onClose: (agreed: Boolean) -> Unit) = GtBottomSheet({ onClose(false) }, title, actions = {
    VoiceConsentButton { onClose(true) }
    GtButton("취소", { onClose(false) }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
}) { VoiceConsentText() }

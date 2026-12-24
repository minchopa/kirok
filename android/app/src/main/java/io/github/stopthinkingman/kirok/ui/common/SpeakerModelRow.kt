package io.github.stopthinkingman.kirok.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.detail.SeparationRules
import io.github.stopthinkingman.kirok.ui.theme.GtIcons

/** Speaker separation model in words, one for each state the download really has. */
object SpeakerModelText {
    data class Text(val title: String, val state: String)

    fun of(state: ModelState, megabytes: Long): Text = when (state) {
        ModelState.Ready -> Text("화자 분리 모델", "준비됨")
        ModelState.Absent -> Text("화자 분리 모델 받기", "약 ${megabytes}MB")
        is ModelState.Failed -> Text("화자 분리 모델 다시 받기", state.message)
        ModelState.WaitingWifi -> Text("화자 분리 모델", "Wi‑Fi에 연결되면 받습니다")
        is ModelState.Downloading -> Text("화자 분리 모델 받는 중", "${state.downloaded / 1_000_000} / ${state.total / 1_000_000}MB")
        ModelState.Verifying, ModelState.Extracting -> Text("화자 분리 모델 받는 중", "받은 파일을 확인하는 중")
        ModelState.Queued -> Text("화자 분리 모델 받는 중", "인터넷에 연결되면 바로 받습니다")
    }

    /** One line, for the start checklist. */
    fun line(state: ModelState): String = of(state, 0).let { if (state == ModelState.Ready) "${it.title} · ${it.state}" else it.title }
}

/** The speaker model with its progress. The download goes on when the screen is left, on Wi-Fi only if set so. */
@Composable
fun SpeakerModelRow() {
    val models = LocalContext.current.graph.sttModels
    if (!models.canDiarize) return
    val states by models.states.collectAsState()
    val state = models.diarizeState(states)
    val idle = state == ModelState.Absent || state is ModelState.Failed
    val text = SpeakerModelText.of(state, SeparationRules.megabytes(models.diarizeDownloadBytes()))
    GtListRow(
        text.title, subtitle = text.state,
        icon = if (state == ModelState.Ready) GtIcons.checkCircle else GtIcons.groups,
        chevron = idle,
        onClick = { if (idle) models.enqueueDiarizeInstall() },
    )
}

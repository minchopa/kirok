package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtTextField
import io.github.stopthinkingman.kirok.ui.voice.ClipButton
import io.github.stopthinkingman.kirok.ui.voice.rememberClipPreview
import io.github.stopthinkingman.kirok.voice.VoiceHint
import io.github.stopthinkingman.kirok.voice.VoiceHints
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceLearner
import io.github.stopthinkingman.kirok.voice.VoiceStore

/** "어느 쪽이 나인가요?": listen to both sides of a call, pick mine; one tap registers me and, with a name, the other one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WhoIsMeSheet(hint: VoiceHint.WhoIsMe, mediaUri: String, onRegister: (me: String, other: String, otherName: String) -> Unit, close: () -> Unit) {
    val preview = rememberClipPreview()
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val me = VoiceHints.picked(hint, chosen)
    // Null: not typed yet, the offer follows the choice.
    var typed by rememberSaveable { mutableStateOf<String?>(null) }
    val name = typed ?: me?.let { VoiceHints.otherName(hint, it) }.orEmpty()
    val problem = name.takeIf { it.isNotBlank() }?.let { VoiceLearnRules.nameProblem(it, setOf(VoiceLearner.SELF_NAME)) }
    GtBottomSheet(close, "어느 쪽이 나인가요?", actions = {
        GtButton("등록", {
            val mine = me ?: return@GtButton
            preview.stop()
            onRegister(mine, hint.sides.first { it.speaker != mine }.speaker, name.trim())
            close()
        }, Modifier.fillMaxWidth(), enabled = me != null && problem == null)
    }) {
        Text("들어 보고 내 목소리를 고르면 다음부터 나와 상대를 구분해 표시합니다.", style = MaterialTheme.typography.bodyMedium)
        Column {
            hint.sides.forEach { side ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).selectable(me == side.speaker, role = Role.RadioButton) { chosen = side.speaker },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val label = side.name.ifBlank { side.label }
                    val playing = preview.playing == side.speaker
                    side.clip?.let { c -> ClipButton(playing, "$label " + if (playing) "듣기 멈춤" else "3초 듣기") { preview.toggle(side.speaker, mediaUri, c.startMs, c.endMs) } }
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                        if (side.clip == null) Text("혼자 말한 부분이 짧아 들려드릴 수 없습니다", style = MaterialTheme.typography.bodySmall)
                    }
                    if (me == side.speaker) Text("나", style = MaterialTheme.typography.labelLarge)
                    RadioButton(me == side.speaker, null, Modifier.padding(8.dp))
                }
            }
        }
        if (me != null) GtTextField(
            name, { typed = it.take(VoiceStore.MAX_NAME) }, Modifier.fillMaxWidth(), label = "상대 이름 (비워 두어도 됩니다)",
            isError = problem != null, supporting = problem,
        )
    }
}

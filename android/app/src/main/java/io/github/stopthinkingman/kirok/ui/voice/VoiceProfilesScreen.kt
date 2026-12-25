@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package io.github.stopthinkingman.kirok.ui.voice

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.db.VoiceProfileEntity
import io.github.stopthinkingman.kirok.data.db.VoiceSampleEntity
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.GtBackButton
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtCard
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.components.GtFit
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtScaffold
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.voice.VoiceHints
import io.github.stopthinkingman.kirok.voice.VoiceNameTaken
import io.github.stopthinkingman.kirok.voice.VoiceThresholds
import kotlinx.coroutines.launch

/** 설정 > 화자 및 음성 지문 > 등록된 목소리: 목록, 이름 변경(별칭 전파), 삭제(별칭 글자 유지·연결 해제), 병합, 전체 삭제. */
@Composable
fun VoiceProfilesScreen(onBack: () -> Unit, onAddOther: () -> Unit = {}) {
    val context = LocalContext.current
    val g = context.graph
    val scope = rememberCoroutineScope()
    val profiles by g.voiceStore.observeProfiles().collectAsState(initial = emptyList())
    val snackbar = remember { SnackbarHostState() }
    fun say(text: String) { scope.launch { snackbar.showSnackbar(text) } }
    var renameId by rememberSaveable { mutableStateOf<Long?>(null) }
    var delete by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var merge by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var deleteAll by remember { mutableStateOf(false) }

    GtScaffold("등록된 목소리", large = false, snackbarHostState = snackbar, navigationIcon = { GtBackButton(onBack) }) { padding ->
        Column(
            Modifier.padding(padding).gtContentWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "내 목소리와 통화·회의에서 이름을 붙인 상대방 목소리를 저장합니다. 통화 녹음은 자동 보강하지 않습니다.",
                style = MaterialTheme.typography.bodySmall,
            )
            GtCard(Modifier.fillMaxWidth()) {
                GtListRow("다른 사람 목소리 등록", chevron = true, onClick = onAddOther)
            }
            if (profiles.isEmpty()) {
                Text("아직 등록된 목소리가 없습니다. 녹음에서 화자 이름을 저장하면 추가됩니다.", style = MaterialTheme.typography.bodyMedium)
            }
            profiles.forEach { p ->
                val samples by g.voiceStore.observeSamples(p.id).collectAsState(initial = emptyList())
                val auto = samples.count { it.origin == VoiceSampleEntity.ORIGIN_AUTO }
                val call = samples.count { it.channel == VoiceThresholds.CHANNEL_CALL }
                val info = VoiceHints.samples(samples.size - auto, auto, samples.size - call, call)
                GtCard(Modifier.fillMaxWidth()) {
                    val about: @Composable (Modifier) -> Unit = { m ->
                        Column(m) {
                            Text(p.name + if (p.isSelf) " (내 목소리)" else "", style = MaterialTheme.typography.titleSmall)
                            Text(info.counts, style = MaterialTheme.typography.labelMedium)
                            Text(info.channels, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    // Next to three buttons in a large font hardly a letter fits: the text gets its own lines then.
                    GtFit(240.dp) { stacked ->
                        Column {
                            if (stacked) about(Modifier)
                            FlowRow {
                                if (!stacked) about(Modifier.weight(1f).align(Alignment.CenterVertically))
                                TextButton({ renameId = p.id }) { Text("이름") }
                                TextButton({ merge = p }, enabled = profiles.size > 1) { Text("병합") }
                                TextButton({ delete = p }) { Text("삭제") }
                            }
                        }
                    }
                    info.hint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (auto > 0) TextButton({ scope.launch {
                        g.voiceStore.book.clearAuto(p.id)
                        say("자동으로 쌓인 샘플을 지웠습니다")
                    } }) { Text("자동으로 쌓인 샘플 ${auto}개 지우기") }
                }
            }
            if (profiles.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                OutlinedButton({ deleteAll = true }, Modifier.fillMaxWidth()) { Text("전체 삭제") }
            }
        }
    }

    profiles.firstOrNull { it.id == renameId }?.let { p ->
        var text by rememberSaveable(p.id) { mutableStateOf(p.name) }
        GtBottomSheet({ renameId = null }, "프로필 이름") {
            OutlinedTextField(text, { text = it.take(30) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("이름") })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.Button({ scope.launch {
                    try {
                        g.voiceStore.renameProfile(p.id, text)
                        renameId = null
                        say("이름을 변경했습니다")
                    } catch (e: VoiceNameTaken) { say(e.message ?: "이미 같은 이름이 있습니다") }
                } }, enabled = text.isNotBlank()) { Text("저장") }
                TextButton({ renameId = null }) { Text("취소") }
            }
        }
    }
    delete?.let { p ->
        GtConfirmDialog(
            "‘${p.name}’ 목소리를 삭제할까요?",
            "이 목소리의 음성 샘플이 지워지고 화자 별칭 연결이 해제됩니다. 화자 이름 글자는 그대로 남습니다.",
            "삭제", {
                delete = null
                scope.launch {
                    g.voiceStore.deleteProfile(p.id)
                    say("목소리를 삭제했습니다")
                }
            }, { delete = null },
        )
    }
    merge?.let { target ->
        val others = profiles.filter { it.id != target.id }
        val selected = remember(target) { mutableStateMapOf<Long, Boolean>() }
        GtBottomSheet({ merge = null }, "${target.name}에 병합") {
            Text("선택한 프로필의 음성 샘플과 화자 연결을 이 프로필로 옮깁니다.", style = MaterialTheme.typography.bodySmall)
            others.forEach { o ->
                Row(Modifier.toggleable(selected[o.id] == true, role = Role.Checkbox, onValueChange = { selected[o.id] = it }), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(selected[o.id] == true, null, Modifier.padding(12.dp))
                    Text(o.name)
                }
            }
            androidx.compose.material3.Button({
                val ids = selected.filterValues { it }.keys.toList()
                merge = null
                scope.launch {
                    g.voiceStore.mergeProfiles(target.id, ids)
                    say("${ids.size}개 프로필을 병합했습니다")
                }
            }, enabled = selected.any { it.value }, modifier = Modifier.fillMaxWidth()) { Text("병합") }
        }
    }
    if (deleteAll) GtConfirmDialog(
        "등록된 목소리를 모두 삭제할까요?",
        "등록된 모든 목소리와 샘플, 화자 연결이 삭제됩니다. 화자 이름 글자는 그대로 남습니다.",
        "전체 삭제", {
            deleteAll = false
            scope.launch {
                g.voiceStore.deleteAll()
                say("등록된 목소리를 모두 삭제했습니다")
            }
        }, { deleteAll = false },
    )
}

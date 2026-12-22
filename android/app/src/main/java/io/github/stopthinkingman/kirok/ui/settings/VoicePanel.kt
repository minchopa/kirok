@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.settings

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtSwitch
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceLearner
import io.github.stopthinkingman.kirok.voice.VoiceModelException
import io.github.stopthinkingman.kirok.voice.VoiceStore
import androidx.compose.material3.OutlinedTextField
import io.github.stopthinkingman.kirok.voice.VoiceModelSpec
import io.github.stopthinkingman.kirok.voice.VoiceModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 설정 > 화자 · 음성 지문 (v0.4.1). Model download obeys the Wi-Fi-only setting via VoiceModelManager. */
@Composable
fun VoiceSettingsGroup(settings: AppSettings, messages: SnackbarHostState, open: (String) -> Unit) {
    val context = LocalContext.current
    val g = context.graph
    val repo = g.settings
    val scope = rememberCoroutineScope()
    fun say(text: String) { scope.launch { messages.showSnackbar(text) } }

    val spec = VoiceModels.byId(settings.voiceModelId) ?: VoiceModels.default
    val progress = remember { MutableStateFlow<Pair<Long, Long>?>(null) }
    val prog by progress.collectAsState()
    var downloading by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(g.voiceModels.isReady(spec)) }
    var error by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var notice by remember { mutableStateOf(false) }
    var offConfirm by remember { mutableStateOf(false) }
    var modelSheet by remember { mutableStateOf(false) }
    var enroll by remember { mutableStateOf(false) }
    val profiles by g.voiceStore.observeProfiles().collectAsState(initial = emptyList())

    LaunchedEffect(spec.id, settings.voiceIdEnabled) { ready = g.voiceModels.isReady(spec) }

    fun startDownload(target: VoiceModelSpec) {
        if (downloading) return
        downloading = true
        error = null
        progress.value = 0L to target.sizeBytes
        job = scope.launch {
            try {
                g.voiceModels.download(target) { done, total -> progress.value = done to total }
                ready = true
                say("음성 모델을 준비했습니다")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = (e as? VoiceModelException)?.message ?: "음성 모델을 내려받지 못했습니다"
                say(error ?: "음성 모델을 내려받지 못했습니다")
            } finally {
                downloading = false
                progress.value = null
                job = null
            }
        }
    }

    // The privacy policy promises that turning this off erases the voice fingerprints. Leaving the screen does not stop it.
    if (offConfirm) GtConfirmDialog(
        "음성 지문을 끌까요?",
        "등록된 목소리 ${profiles.size}명과 녹음별 음성 지문이 이 기기에서 바로 지워지며 되돌릴 수 없습니다. " +
            "녹음, 전사문, 화자 이름은 그대로 남습니다. 이미 만든 백업에 든 음성 지문은 지워지지 않습니다.",
        "끄고 지우기", {
            offConfirm = false
            val download = job
            g.voiceLearner.turnOffInBackground { download?.cancelAndJoin() }
        }, { offConfirm = false }, destructive = true,
    )

    if (notice) GtConfirmDialog(
        "음성 지문을 켤까요?",
        "화자 음성 지문(생체 정보 성격의 임베딩)은 이 기기에만 저장하며, 전사문·요약 서버로 전송하지 않습니다. " +
            "모델은 필요할 때만 내려받고(약 ${spec.sizeBytes / 1_048_576} MB), 설정에서 끄거나 등록된 목소리를 삭제하면 즉시 지워집니다.",
        "켜기", {
            notice = false
            scope.launch { g.voiceLearner.turnOn() }
            if (!g.voiceModels.isReady(spec)) startDownload(spec)
        }, { notice = false }, destructive = false,
    )

    val mb = spec.sizeBytes / 1_048_576
    SettingsSummaryCard(
        io.github.stopthinkingman.kirok.ui.theme.GtIcons.recordVoiceOver,
        if (settings.voiceIdEnabled) "음성 지문 인식 켜짐" else "음성 지문 인식 꺼짐",
        listOf(SummaryLine(io.github.stopthinkingman.kirok.ui.theme.GtIcons.groups, "등록된 목소리 ${profiles.size}명", profiles.isNotEmpty())),
    )
    SettingsGroup(header = "음성 지문", footer = "등록한 목소리와 일치하면 화자 대신 이름을 표시합니다. 음성 지문은 이 기기에만 저장됩니다.") {
        SettingsRow("이름 자동 표시") {
            GtSwitch(settings.voiceIdEnabled, { on ->
                if (on) notice = true
                else offConfirm = true
            })
        }
        if (settings.voiceIdEnabled) {
            when {
                downloading -> {
                    val p = prog
                    val fraction = if (p != null && p.second > 0) (p.first.toFloat() / p.second).coerceIn(0f, 1f) else 0f
                    Column {
                        SettingsRow("음성 지문 준비 중", value = p?.let { "${it.first / 1_048_576} / ${it.second / 1_048_576} MB" },
                            trailing = { TextButton({ job?.cancel() }) { Text("취소") } })
                        LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
                    }
                }
                !ready -> SettingsRow("음성 지문 준비", value = if (error != null) "다시 시도" else "$mb MB",
                    titleColor = if (error != null) Gt.colors.error else null, chevron = true, onClick = { startDownload(spec) })
                else -> Unit
            }
        }
        SettingsRow("등록된 목소리", value = "${profiles.size}명", chevron = true, onClick = { open("voices") })
        SettingsRow("다른 사람 목소리 등록", chevron = true, onClick = { open("voices/add") })
        SettingsRow("내 목소리 등록", chevron = true, onClick = {
            if (!settings.voiceIdEnabled) say(io.github.stopthinkingman.kirok.voice.VoiceLearner.OFF)
            else if (!g.voiceModels.isReady(spec)) {
                say("음성 모델을 먼저 내려받아 주세요")
                startDownload(spec)
            } else enroll = true
        })
    }
    SettingsGroup(header = "백업") {
        SettingsRow("PC 백업에 음성 지문 포함") {
            GtSwitch(settings.voiceBackupPc, { on -> scope.launch { repo.setVoiceBackupPc(on) } })
        }
    }
    var advanced by remember { mutableStateOf(false) }
    SettingsGroup(header = "고급") {
        SettingsRow("모델 설정", value = if (advanced) "접기" else "펼치기", onClick = { advanced = !advanced })
        if (advanced) {
            SettingsRow("음성 모델", value = spec.displayName, chevron = true, onClick = { if (!downloading) modelSheet = true })
            SettingsRow("모델 상태", value = when {
                downloading -> "내려받는 중"
                ready -> "준비됨"
                else -> "내려받지 않음"
            })
        }
    }

    if (modelSheet) GtBottomSheet({ modelSheet = false }, "음성 모델 선택") {
        VoiceModels.candidates.forEach { candidate ->
            GtListRow(
                candidate.displayName,
                subtitle = "${candidate.sizeBytes / 1_048_576} MB",
                value = if (candidate.id == spec.id) "현재" else null,
                onClick = {
                    modelSheet = false
                    scope.launch {
                        job?.cancelAndJoin()
                        repo.setVoiceModelId(candidate.id)
                        if (settings.voiceIdEnabled) startDownload(candidate)
                    }
                },
            )
        }
        Text("모델은 앱에 포함되지 않으며 처음 켤 때 한 번만 내려받습니다. Wi‑Fi 전용 설정을 따릅니다.", style = MaterialTheme.typography.bodySmall)
    }

    if (enroll) VoiceEnrollSheet(
        spec = spec,
        onDismiss = { enroll = false },
        onDone = { msg -> say(msg) },
    )
}

/**
 * Read-aloud enrollment entirely in memory (no audio file written): records until 5 s of voiced speech is captured
 * (silence does not count; gives up after 15 s). [isSelf] = "내 목소리"; otherwise the sheet asks for a name.
 */
@SuppressLint("MissingPermission")
@Composable
fun VoiceEnrollSheet(
    spec: VoiceModelSpec,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
    isSelf: Boolean = true,
    selfNames: Set<String> = emptySet(),
) {
    val context = LocalContext.current
    val g = context.graph
    val scope = rememberCoroutineScope()
    val voicedFlow = remember { MutableStateFlow(0L) }
    val voicedMs by voicedFlow.collectAsState()
    var recording by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var name by remember { mutableStateOf("") }
    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val target = VoiceLearnRules.MIN_SPEECH_MS
    val seconds = target / 1000

    fun start() {
        if (recording) return
        if (!isSelf) VoiceLearnRules.nameProblem(name, selfNames)?.let { error = it; return }
        if (!g.voiceModels.isReady(spec)) { error = "음성 모델을 먼저 내려받아 주세요"; return }
        error = null
        recording = true
        job = scope.launch {
            try {
                val (samples, count) = withContext(Dispatchers.IO) { recordVoiced { voicedFlow.value = it } }
                val problem = g.voiceLearner.enrollRecorded(if (isSelf) VoiceLearner.SELF_NAME else name, samples, count, isSelf)
                if (problem != null) error = problem
                else {
                    onDone(if (isSelf) "내 목소리를 등록했습니다" else "${name.trim()} 목소리를 기억했어요")
                    onDismiss()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "녹음 등록에 실패했습니다"
            } finally {
                recording = false
                voicedFlow.value = 0
                job = null
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
        if (granted) start() else error = "마이크 권한이 필요합니다"
    }

    GtBottomSheet({ if (!recording) onDismiss() }, if (isSelf) "내 목소리 등록" else "직접 녹음") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!isSelf) OutlinedTextField(
                name, { name = it.take(VoiceStore.MAX_NAME) }, Modifier.fillMaxWidth(),
                singleLine = true, enabled = !recording, label = { Text("이름") },
            )
            Text(
                if (isSelf) "${seconds}초 정도 평소 목소리로 말해 주세요. 파일로 저장하지 않습니다."
                else "등록할 사람이 ${seconds}초 정도 말하게 해 주세요. 파일로 저장하지 않습니다.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (recording) {
                Text("듣는 중… ${(voicedMs / 1000).coerceAtMost(seconds)}초 / ${seconds}초")
                LinearProgressIndicator({ (voicedMs.toFloat() / target).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (!recording) {
                Button({
                    if (hasPermission) start() else permission.launch(Manifest.permission.RECORD_AUDIO)
                }, modifier = Modifier.fillMaxWidth(), enabled = isSelf || name.isNotBlank()) { Text(if (error == null) "녹음 시작" else "다시 시도") }
            } else {
                OutlinedButton({ job?.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("취소") }
            }
        }
    }
}

/**
 * Records 16 kHz mono PCM16 into memory until [VoiceLearnRules.MIN_SPEECH_MS] of voiced audio is captured or
 * [VoiceLearnRules.MAX_RECORD_MS] passes. Runs on the IO dispatcher. Returns the samples and the filled count.
 */
private suspend fun recordVoiced(onVoicedMs: (Long) -> Unit): Pair<FloatArray, Int> {
    val rate = 16_000
    val capacity = (rate * VoiceLearnRules.MAX_RECORD_MS / 1000).toInt()
    val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val bufferSize = maxOf(minBuf, rate * 2)
    val recorder = AudioRecord(
        MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize,
    )
    val samples = FloatArray(capacity)
    var count = 0
    var lastCheck = 0
    try {
        require(recorder.state == AudioRecord.STATE_INITIALIZED) { "마이크를 열 수 없습니다" }
        recorder.startRecording()
        val buf = ShortArray(1600)
        while (count < capacity) {
            currentCoroutineContext().ensureActive()
            val n = recorder.read(buf, 0, minOf(buf.size, capacity - count))
            if (n < 0) throw IllegalStateException("녹음에 실패했습니다")
            for (i in 0 until n) samples[count + i] = buf[i] / 32768f
            count += n
            if (count - lastCheck >= rate / 4) { // re-evaluate voiced time every 250 ms
                lastCheck = count
                val voiced = VoiceLearnRules.voicedMs(samples, count)
                onVoicedMs(voiced)
                if (voiced >= VoiceLearnRules.MIN_SPEECH_MS) break
            }
        }
    } finally {
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
    }
    return samples to count
}

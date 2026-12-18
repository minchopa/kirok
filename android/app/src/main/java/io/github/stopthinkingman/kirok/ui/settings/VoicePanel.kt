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
import io.github.stopthinkingman.kirok.voice.Fbank
import io.github.stopthinkingman.kirok.voice.VoiceEmbedder
import io.github.stopthinkingman.kirok.voice.VoiceModelException
import io.github.stopthinkingman.kirok.voice.VoiceModelSpec
import io.github.stopthinkingman.kirok.voice.VoiceModels
import io.github.stopthinkingman.kirok.voice.VoiceThresholds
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

    if (notice) GtConfirmDialog(
        "음성 지문을 켤까요?",
        "화자 음성 지문(생체 정보 성격의 임베딩)은 이 기기에만 저장하며, 전사문·요약 서버로 전송하지 않습니다. " +
            "모델은 필요할 때만 내려받고(약 ${spec.sizeBytes / 1_048_576} MB), 설정에서 끄거나 등록된 목소리를 삭제하면 즉시 지워집니다.",
        "켜기", {
            notice = false
            scope.launch { repo.setVoiceIdEnabled(true) }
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
                else scope.launch {
                    job?.cancelAndJoin()
                    repo.setVoiceIdEnabled(false)
                }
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
        SettingsRow("내 목소리 등록", chevron = true, onClick = {
            if (!g.voiceModels.isReady(spec)) {
                say("음성 모델을 먼저 내려받아 주세요")
                if (settings.voiceIdEnabled) startDownload(spec)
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

/** 10-second read-aloud enrollment entirely in memory (no audio file written). */
@SuppressLint("MissingPermission")
@Composable
fun VoiceEnrollSheet(spec: VoiceModelSpec, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    val context = LocalContext.current
    val g = context.graph
    val scope = rememberCoroutineScope()
    val elapsedFlow = remember { MutableStateFlow(0) }
    val elapsed by elapsedFlow.collectAsState()
    var recording by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }

    fun start() {
        if (recording) return
        error = null
        recording = true
        job = scope.launch {
            try {
                val embedding = withContext(Dispatchers.IO) {
                    val samples = recordTenSeconds { frames -> elapsedFlow.value = frames }
                    require(samples.isNotEmpty()) { "녹음된 소리가 없습니다" }
                    val modelFile = g.voiceModels.modelFile(spec)
                    require(modelFile.isFile) { "음성 모델이 없습니다" }
                    VoiceEmbedder.open(modelFile.toPath()).use { embedder ->
                        embedder.embedSamples(samples)
                    } to samples.size
                }
                val (vector, frames) = embedding
                val profileId = g.voiceStore.ensureProfile("나", isSelf = true)
                g.voiceStore.addSample(
                    profileId, spec.id, vector, VoiceThresholds.CHANNEL_MIC,
                    frames * 1000L / Fbank.SAMPLE_RATE,
                )
                onDone("내 목소리를 등록했습니다")
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "녹음 등록에 실패했습니다"
            } finally {
                recording = false
                elapsedFlow.value = 0
                job = null
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
        if (granted) start() else error = "마이크 권한이 필요합니다"
    }

    GtBottomSheet({ if (!recording) onDismiss() }, "내 목소리 등록") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("10초 동안 평소 목소리로 문장을 읽어 주세요. 녹음은 메모리에서만 처리하고 파일로 저장하지 않습니다.", style = MaterialTheme.typography.bodySmall)
            val seconds = elapsed / Fbank.SAMPLE_RATE
            Text(if (recording) "녹음 중… ${seconds}초 / 10초" else "대기 중")
            if (recording) LinearProgressIndicator({ (elapsed / (Fbank.SAMPLE_RATE * 10f)).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!recording) {
                    Button({
                        if (hasPermission) start() else permission.launch(Manifest.permission.RECORD_AUDIO)
                    }, modifier = Modifier.fillMaxWidth()) { Text(if (error == null) "녹음 시작" else "다시 시도") }
                } else {
                    OutlinedButton({ job?.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("취소") }
                }
            }
        }
    }
}

/** Records 10 s of 16 kHz mono PCM16 into memory. Runs on the IO dispatcher. */
private suspend fun recordTenSeconds(onFrames: (Int) -> Unit): FloatArray {
    val rate = 16_000
    val target = rate * 10
    val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val bufferSize = maxOf(minBuf, rate * 2)
    val recorder = AudioRecord(
        MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize,
    )
    val samples = ShortArray(target)
    var count = 0
    try {
        require(recorder.state == AudioRecord.STATE_INITIALIZED) { "마이크를 열 수 없습니다" }
        recorder.startRecording()
        val buf = ShortArray(1600)
        while (count < target) {
            currentCoroutineContext().ensureActive()
            val n = recorder.read(buf, 0, minOf(buf.size, target - count))
            if (n < 0) throw IllegalStateException("녹음에 실패했습니다")
            if (n > 0) {
                System.arraycopy(buf, 0, samples, count, n)
                count += n
                onFrames(count)
            }
        }
    } finally {
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
    }
    return FloatArray(count) { samples[it] / 32768f }
}

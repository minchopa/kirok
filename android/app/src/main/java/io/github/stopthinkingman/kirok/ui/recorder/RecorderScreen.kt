package io.github.stopthinkingman.kirok.ui.recorder

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.recorder.InterruptionPolicy
import io.github.stopthinkingman.kirok.recorder.RecorderService
import io.github.stopthinkingman.kirok.recorder.RecorderStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
private data class PendingCapture(val tMs: Long, val path: String)

class RecorderViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app.graph
    val ui = RecorderService.state

    @OptIn(ExperimentalCoroutinesApi::class)
    val moments: StateFlow<List<MomentEntity>> = ui.map { it.sessionId }.flatMapLatestCompat()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun kotlinx.coroutines.flow.Flow<Long?>.flatMapLatestCompat() =
        flatMapLatest { id -> if (id == null) flowOf(emptyList()) else g.moments.observeSession(id) }

    fun note(tMs: Long, text: String) {
        val id = ui.value.sessionId ?: return
        viewModelScope.launch { g.moments.mark(null, id, tMs, text, MomentEntity.ORIGIN_LIVE) }
    }

    fun deleteMoment(id: Long) = viewModelScope.launch { g.moments.delete(id) }

    /** §5.5: the capture request is kept in the session row so an activity re-creation still gets the result. */
    fun prepareCapture(tMs: Long): Uri? {
        val id = ui.value.sessionId ?: return null
        val ctx = getApplication<Application>()
        val f = File(File(ctx.cacheDir, "captures").apply { mkdirs() }, UUID.randomUUID().toString() + ".jpg")
        viewModelScope.launch {
            val dao = g.db.recorderSessions()
            dao.get(id)?.let { dao.update(it.copy(pendingCaptureJson = Json.encodeToString(PendingCapture.serializer(), PendingCapture(tMs, f.path)))) }
        }
        return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }

    fun captureResult(ok: Boolean) = viewModelScope.launch {
        val id = ui.value.sessionId ?: return@launch
        val dao = g.db.recorderSessions()
        val s = dao.get(id) ?: return@launch
        val pc = s.pendingCaptureJson?.let { runCatching { Json.decodeFromString(PendingCapture.serializer(), it) }.getOrNull() } ?: return@launch
        dao.update(s.copy(pendingCaptureJson = null))
        val f = File(pc.path)
        if (ok && f.exists() && f.length() > 0) {
            runCatching { g.moments.attachPhoto(null, id, pc.tMs, Uri.fromFile(f), deleteSource = true, origin = MomentEntity.ORIGIN_LIVE) }
        }
        f.delete()
    }

    fun pickedPhoto(tMs: Long, uri: Uri) = viewModelScope.launch {
        val id = ui.value.sessionId ?: return@launch
        runCatching { g.moments.attachPhoto(null, id, tMs, uri, deleteSource = false, origin = MomentEntity.ORIGIN_LIVE) }
    }

    suspend fun noticeShown() = g.settings.current().recorderNoticeShown
    fun ackNotice() = viewModelScope.launch { g.settings.setRecorderNoticeShown() }
    suspend fun costOf(ms: Long) = g.settings.current().let { it.costLabel(it.sttBudget.estimateMicros(ms)) }
}

/** §5.1 recording screen. Starting is only possible from here (a visible activity). */
@Composable
fun RecorderScreen(onBack: () -> Unit, openDetail: (Long) -> Unit, vm: RecorderViewModel = viewModel()) {
    val context = LocalContext.current
    val ui by vm.ui.collectAsState()
    val moments by vm.moments.collectAsState()
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf(false) }
    var noteAt by rememberSaveable { mutableStateOf<Long?>(null) }
    var photoAt by rememberSaveable { mutableStateOf<Long?>(null) }
    var preError by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }

    fun tryStart() {
        val am = context.getSystemService(AudioManager::class.java)
        preError = when {
            !InterruptionPolicy.canStart(am.mode) -> RecorderService.CALL_BLOCK_MESSAGE
            !RecorderStorage.canStart(context.filesDir.usableSpace) -> "저장 공간이 200MB 미만이라 녹음을 시작할 수 없어요"
            else -> null
        }
        if (preError == null) RecorderService.start(context)
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) tryStart() else preError = "마이크 권한이 없으면 녹음할 수 없어요"
    }
    fun requestStart() {
        scope.launch {
            if (!vm.noticeShown()) { notice = true; return@launch }
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) tryStart()
            else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> vm.captureResult(ok) }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val t = photoAt
        if (uri != null && t != null) vm.pickedPhoto(t, uri)
        photoAt = null
    }

    LaunchedEffect(ui.lastRecordingId) {
        ui.lastRecordingId?.let { id ->
            val ms: Long = context.graph.db.recordings().get(id)?.durationMs ?: 0L
            val row = context.graph.db.recordings().get(id)
            val wifi = if (io.github.stopthinkingman.kirok.data.budget.WifiWait.showsWaiting(context.graph.settings.current().wifiOnly, io.github.stopthinkingman.kirok.util.NetworkGate.isMetered(context))) " · ${io.github.stopthinkingman.kirok.data.budget.WifiWait.QUEUED_SNACK}" else ""
            val msg = if (row?.state == io.github.stopthinkingman.kirok.data.model.RecordingState.QUEUED) "저장했어요 · 전사를 시작합니다(예상 ${vm.costOf(ms)})$wifi"
                else "저장했어요 · 상세 화면에서 처리할 수 있어요"
            // Navigate before consuming: clearing the key cancels this effect.
            openDetail(id)
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            RecorderService.consumeLastRecording()
        }
    }
    LaunchedEffect(ui.message) { ui.message?.let { snackbar.showSnackbar(it); RecorderService.clearMessage() } }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onBack) { Text("←") }
                Text(
                    when (ui.status) {
                        RecorderService.Status.IDLE -> "현장 녹음"
                        RecorderService.Status.STARTING -> "녹음 준비 중…"
                        RecorderService.Status.RECORDING -> "녹음 중"
                        RecorderService.Status.PAUSED -> "일시정지"
                        RecorderService.Status.SAVING -> "저장 중…"
                    },
                    style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f),
                )
                Text("● " + TranscriptFormatter.timestamp(ui.positionMs), style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(24.dp))
            LinearProgressIndicator(progress = { ui.level }, modifier = Modifier.fillMaxWidth().height(12.dp))
            ui.pausedReason?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            preError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            Spacer(Modifier.height(16.dp))
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(moments.sortedByDescending { it.tMs }, key = { it.id }) { m ->
                    ListItem(
                        headlineContent = { Text(m.text ?: if (m.photoPath != null) "(사진)" else "표시") },
                        leadingContent = { Text("⚑ " + TranscriptFormatter.timestamp(m.tMs)) },
                        supportingContent = m.photoText?.let { t -> { Text(t.take(60), maxLines = 1) } },
                        trailingContent = { TextButton({ vm.deleteMoment(m.id) }) { Text("삭제") } },
                    )
                }
            }
            val active = ui.status == RecorderService.Status.RECORDING || ui.status == RecorderService.Status.PAUSED
            if (active) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ RecorderService.send(context, RecorderService.ACTION_MARK) }) { Text("⚑ 표시") }
                    // The note's time is when the sheet opened, not when typing finished (§5.5).
                    OutlinedButton({ noteAt = ui.positionMs }) { Text("메모") }
                    OutlinedButton({ photoAt = ui.positionMs }) { Text("사진") }
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (ui.status == RecorderService.Status.PAUSED) Button({ RecorderService.send(context, RecorderService.ACTION_RESUME) }) { Text("▶ 재개") }
                    else FilledTonalButton({ RecorderService.send(context, RecorderService.ACTION_PAUSE) }) { Text("⏸ 일시정지") }
                    Button({ RecorderService.send(context, RecorderService.ACTION_STOP) }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("■ 종료") }
                }
            } else if (ui.status == RecorderService.Status.IDLE) {
                Button(::requestStart, Modifier.fillMaxWidth().height(56.dp)) { Text("● 녹음 시작") }
                Text("녹음은 기기의 Recordings/Kirok 폴더에 저장됩니다", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            } else {
                CircularProgressIndicator()
            }
        }
    }

    if (notice) AlertDialog(
        onDismissRequest = { notice = false },
        title = { Text("녹음 전에 확인해 주세요") },
        text = {
            Text(
                "녹음 파일은 이 기기에 저장됩니다. '이 폰에서 전사(무료)'는 기기 안에서 전사하고, 다른 엔진은 전사할 때만 선택한 엔진(Google, OpenRouter·Azure 또는 내 PC)으로 전송합니다.\n\n" +
                    "대화에 참여하지 않은 다른 사람들 사이의 대화를 녹음하는 것은 법으로 금지될 수 있습니다.\n\n" +
                    "녹음 중에는 알림과 시스템 마이크 표시가 항상 보입니다.",
            )
        },
        confirmButton = { TextButton({ notice = false; vm.ackNotice(); scope.launch { kotlinx.coroutines.delay(150); requestStartAfterNotice(context, micPermission::launch, ::tryStart) } }) { Text("확인") } },
        dismissButton = { TextButton({ notice = false }) { Text("취소") } },
    )

    noteAt?.let { t ->
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { noteAt = null },
            title = { Text("메모 · ${TranscriptFormatter.timestamp(t)}") },
            text = { OutlinedTextField(text, { text = it.take(500) }, Modifier.fillMaxWidth()) },
            confirmButton = { TextButton({ if (text.isNotBlank()) vm.note(t, text); noteAt = null }) { Text("저장") } },
            dismissButton = { TextButton({ noteAt = null }) { Text("취소") } },
        )
    }

    photoAt?.let { t ->
        AlertDialog(
            onDismissRequest = { photoAt = null },
            title = { Text("사진 · ${TranscriptFormatter.timestamp(t)}") },
            text = { Text("사진은 위치 정보(EXIF)를 지우고 앱 안에만 저장합니다. 촬영하는 동안에도 녹음은 계속됩니다.") },
            confirmButton = {
                TextButton({
                    vm.prepareCapture(t)?.let { uri -> runCatching { camera.launch(uri) } }
                    photoAt = null
                }) { Text("사진 찍기") }
            },
            dismissButton = { TextButton({ gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("앨범에서") } },
        )
    }
}

private fun requestStartAfterNotice(context: android.content.Context, ask: (String) -> Unit, start: () -> Unit) {
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
    else ask(Manifest.permission.RECORD_AUDIO)
}

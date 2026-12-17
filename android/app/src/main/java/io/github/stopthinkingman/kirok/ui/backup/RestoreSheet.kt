@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.stopthinkingman.kirok.ui.backup

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupRunner
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.components.GtBanner
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtTextField
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Restore steps shown by [RestoreUi]: fetch / verify → preview (always, §6.2) → apply → result. */
sealed class RestoreState {
    object Idle : RestoreState()
    data class Working(val message: String) : RestoreState()
    data class NeedPassword(val uri: Uri, val wrong: Boolean = false) : RestoreState()
    data class Preview(val staged: BackupRunner.Staged, val preview: RestoreEngine.Preview) : RestoreState()
    data class Done(val applied: BackupRunner.Applied, val audioFromPc: Boolean) : RestoreState()
    data class Failed(val message: String) : RestoreState()
}

class RestoreController(private val context: Context, private val scope: CoroutineScope) {
    var state by mutableStateOf<RestoreState>(RestoreState.Idle)
        private set
    private val runner get() = context.graph.backup

    private fun fail(e: Throwable) {
        state = RestoreState.Failed(
            when (e) {
                is BackupException -> e.message ?: "복원하지 못했습니다"
                else -> BackupClient.messageKo(e)
            },
        )
    }

    fun fromPc(deviceId: String, snapshotId: String? = null) = scope.launch {
        state = RestoreState.Working("PC에서 기록을 받는 중…")
        try {
            val st = runner.stageFromPc(deviceId, snapshotId)
            state = RestoreState.Preview(st, kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runner.preview(st) })
        } catch (e: Exception) { fail(e) }
    }

    fun fromFile(uri: Uri, password: CharArray? = null) = scope.launch {
        if (password == null && runner.isEncrypted(uri)) { state = RestoreState.NeedPassword(uri); return@launch }
        state = RestoreState.Working("백업 파일을 확인하는 중…")
        try {
            val st = runner.stageFromFile(uri, password, wantAudio = true)
            state = RestoreState.Preview(st, kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runner.preview(st) })
        } catch (e: BackupException.WrongPassword) {
            state = RestoreState.NeedPassword(uri, wrong = true)
        } catch (e: Exception) { fail(e) } finally { password?.fill(' ') }
    }

    fun apply(p: RestoreState.Preview, revive: Boolean, importSettings: Boolean, continueSet: Boolean, audioFromPc: Boolean) = scope.launch {
        state = RestoreState.Working("복원하는 중… 앱을 닫지 마세요")
        try {
            val applied = runner.apply(p.staged, RestoreEngine.Options(reviveDeleted = revive, importSettings = importSettings && p.preview.emptyDevice), continueSet)
            if (kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runner.placeholders().isNotEmpty() }) WorkScheduler.enqueueRestoreAudio(context, download = audioFromPc)
            state = RestoreState.Done(applied, audioFromPc)
        } catch (e: Exception) { fail(e) }
    }

    fun dismiss() {
        val staged = (state as? RestoreState.Preview)?.staged
        if (staged != null) scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            staged.dir.deleteRecursively()
            runCatching { runner.pruneRestoreAudio() }
        }
        state = RestoreState.Idle
    }
}

@Composable
fun rememberRestoreController(): RestoreController {
    val context = LocalContext.current
    // The app scope, not the screen's: rotating or leaving the screen must never cancel a restore half way.
    return remember { RestoreController(context.applicationContext, (context.applicationContext as io.github.stopthinkingman.kirok.KirokApp).appScope) }
}

private fun engineLabel(key: String?): String? = when (SttEngineId.entries.firstOrNull { it.key == key || it.name == key }) {
    SttEngineId.GEMINI -> "Gemini (Google)"
    SttEngineId.MAI_2_5 -> "MAI-Transcribe 2.5"
    SttEngineId.LOCAL_COHERE -> "PC 로컬 전사"
    SttEngineId.ON_DEVICE -> "이 폰에서 전사(무료)"
    SttEngineId.AUTO -> "자동 선택"
    null -> null
}

/** Renders the current [RestoreState] as sheets. [onFinished] after the result was acknowledged. */
@Composable
fun RestoreUi(c: RestoreController, onFinished: () -> Unit = {}) {
    when (val s = c.state) {
        RestoreState.Idle -> Unit
        is RestoreState.Working -> GtBottomSheet({}, "복원") {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator()
                Text(s.message)
            }
        }
        is RestoreState.NeedPassword -> {
            var pw by remember(s) { mutableStateOf("") }
            GtBottomSheet({ c.dismiss() }, "백업 암호") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (s.wrong) GtBanner("암호가 맞지 않거나 파일이 손상되었습니다", tone = Tone.ERROR)
                    GtTextField(pw, { pw = it }, label = "암호", visualTransformation = PasswordVisualTransformation())
                    GtButton("열기", { c.fromFile(s.uri, pw.toCharArray()); pw = "" }, Modifier.fillMaxWidth(), enabled = pw.isNotEmpty())
                }
            }
        }
        is RestoreState.Preview -> PreviewSheet(c, s)
        is RestoreState.Done -> GtBottomSheet({ c.dismiss(); onFinished() }, "복원 완료") {
            val r = s.applied.result
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("가져온 녹음 ${r.inserted + r.filled}개 · 이미 있던 녹음 ${r.existing}개")
                if (r.skippedInFlight > 0) Text("처리 중이던 녹음 ${r.skippedInFlight}개는 건너뛰었습니다")
                if (r.failedThreads > 0) Text("읽지 못한 질문 기록 ${r.failedThreads}개는 건너뛰었습니다")
                Text("복원된 녹음은 자동으로 전사하거나 요약하지 않습니다. 원본 오디오는 이 기기에서 먼저 찾고" +
                    if (s.audioFromPc) ", 없으면 Wi‑Fi에서 PC 백업에서 받습니다." else " 없으면 상세 화면에서 연결할 수 있습니다.",
                    style = Gt.type.caption)
                if (r.safFolders.isNotEmpty()) Text("SAF 감지 폴더 ${r.safFolders.size}개는 이 기기에서 다시 지정해 주세요", style = Gt.type.caption)
                GtButton("확인", { c.dismiss(); onFinished() }, Modifier.fillMaxWidth())
            }
        }
        is RestoreState.Failed -> GtBottomSheet({ c.dismiss() }, "복원하지 못했습니다") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(s.message)
                Text("이 기기의 기록은 바뀌지 않았습니다.", style = Gt.type.caption)
                GtButton("닫기", { c.dismiss() }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
            }
        }
    }
}

@Composable
private fun PreviewSheet(c: RestoreController, s: RestoreState.Preview) {
    val p = s.preview
    val m = p.manifest
    var revive by remember(s) { mutableStateOf(false) }
    var continueSet by remember(s) { mutableStateOf(s.staged.fromPc != null && p.emptyDevice) }
    var importSettings by remember(s) { mutableStateOf(p.emptyDevice) }
    var audioFromPc by remember(s) { mutableStateOf(s.staged.fromPc != null && p.audio > 0) }
    GtBottomSheet({ c.dismiss() }, "복원 미리보기") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val stamp = m.createdAt.replace('T', ' ').removeSuffix("Z").take(16)
            Text(stamp + (m.device.name.takeIf { it.isNotBlank() }?.let { " · $it 에서 백업" } ?: ""), style = Gt.type.supporting)
            Text("가져올 녹음 ${p.toImport}개 · 이미 있는 녹음 ${p.existing}개 · 삭제 기록 ${p.tombstones}개")
            Text(if (p.audio > 0) "원본 오디오 ${p.audio}개" else "원본 오디오 0개 (이 백업에는 오디오가 없습니다)")
            if (p.locallyDeleted > 0) CheckRow("이 기기에서 삭제한 녹음 ${p.locallyDeleted}개도 되살리기", revive) { revive = it }
            if (s.staged.fromPc != null && p.audio > 0) CheckRow("PC에서 원본 오디오 받기 (Wi‑Fi에서만)", audioFromPc) { audioFromPc = it }
            if (s.staged.fromPc != null && p.emptyDevice) CheckRow("이 백업을 이어서 사용", continueSet, "이전 기기를 계속 쓴다면 끄세요") { continueSet = it }
            if (p.emptyDevice) {
                CheckRow("설정도 가져오기", importSettings, engineLabel(p.sttEngine)?.let { "전사 엔진: $it 으로 전송하는 데 동의합니다" }) { importSettings = it }
            }
            Text("API 키와 PC 연결은 보안을 위해 백업되지 않습니다. 복원한 녹음은 자동으로 처리되지 않습니다.", style = Gt.type.caption)
            GtButton("복원", { c.apply(s, revive, importSettings, continueSet, audioFromPc) }, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun CheckRow(text: String, checked: Boolean, note: String? = null, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange)
        Column {
            Text(text)
            note?.let { Text(it, style = Gt.type.caption) }
        }
    }
}

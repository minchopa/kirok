@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.stopthinkingman.kirok.ui.backup

import android.content.Context
import android.net.Uri
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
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
import io.github.stopthinkingman.kirok.data.backup.DriveRestoreRules
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveErrors
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.components.GtBanner
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtTextField
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Where a restore is being opened from (file picker URI or a downloaded Drive file). */
sealed class RestoreInput {
    data class FileUri(val uri: Uri) : RestoreInput()
    data class DriveFile(val file: File, val driveAudio: Boolean = false) : RestoreInput()
}

/** Restore steps shown by [RestoreUi]: fetch / verify → preview (always, §6.2) → apply → result. */
sealed class RestoreState {
    object Idle : RestoreState()
    data class Working(val message: String) : RestoreState()
    data class NeedPassword(val input: RestoreInput, val wrong: Boolean = false) : RestoreState()
    data class Preview(val staged: BackupRunner.Staged, val preview: RestoreEngine.Preview) : RestoreState()
    data class Done(val applied: BackupRunner.Applied, val downloadAudio: Boolean, val fromDrive: Boolean = false) : RestoreState()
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
                is DriveException -> DriveErrors.messageKo(e)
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
        val input = RestoreInput.FileUri(uri)
        if (password == null && runner.isEncrypted(uri)) { state = RestoreState.NeedPassword(input); return@launch }
        stageAndPreview(input, password)
    }

    fun fromDriveArchive(archive: DriveFile) = scope.launch {
        state = RestoreState.Working("Google Drive에서 기록을 받는 중…")
        try {
            val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runner.downloadDriveArchive(archive) }
            val driveAudio = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runner.driveAudioAvailable() }
            fromDrive(file, null, driveAudio)
        } catch (e: Exception) { fail(e) }
    }

    /** §4.5-3: same body as [fromFile] plus `fromDrive = true` (and the Drive audio preview flag). */
    fun fromDrive(file: File, password: CharArray? = null, driveAudio: Boolean = false) = scope.launch {
        val input = RestoreInput.DriveFile(file, driveAudio)
        if (password == null && runner.isEncrypted { file.inputStream() }) { state = RestoreState.NeedPassword(input); return@launch }
        stageAndPreview(input, password, driveAudio)
    }

    private suspend fun stageAndPreview(input: RestoreInput, password: CharArray?, driveAudio: Boolean = false) {
        state = RestoreState.Working("백업 파일을 확인하는 중…")
        try {
            val st = when (input) {
                is RestoreInput.FileUri -> runner.stageFromFile(input.uri, password, wantAudio = true)
                is RestoreInput.DriveFile -> runner.stageFromFile(
                    { input.file.inputStream() }, password, wantAudio = false,
                    fromDrive = true, tempFile = input.file, driveAudio = driveAudio,
                )
            }
            state = RestoreState.Preview(st, kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runner.preview(st) })
        } catch (e: BackupException.WrongPassword) {
            state = RestoreState.NeedPassword(input, wrong = true)
        } catch (e: Exception) {
            if (input is RestoreInput.DriveFile) input.file.delete()
            fail(e)
        } finally { password?.fill(' ') }
    }

    fun apply(p: RestoreState.Preview, revive: Boolean, importSettings: Boolean, continueSet: Boolean, downloadAudio: Boolean) = scope.launch {
        state = RestoreState.Working("복원하는 중… 앱을 닫지 마세요")
        try {
            val applied = runner.apply(p.staged, RestoreEngine.Options(reviveDeleted = revive, importSettings = importSettings && p.preview.emptyDevice), continueSet)
            if (withContext(Dispatchers.IO) { runCatching { runner.pruneRestoreAudio() }; runner.placeholders().isNotEmpty() }) WorkScheduler.enqueueRestoreAudio(context, download = downloadAudio)
            state = RestoreState.Done(applied, downloadAudio, p.staged.fromDrive)
        } catch (e: Exception) {
            fail(e)
            // Its audio is no use any more. The rest stays for the next start, which may have to finish it.
            withContext(Dispatchers.IO) { runCatching { runner.pruneRestoreAudio() } }
        }
    }

    fun dismiss() {
        val s = state
        val staged = (s as? RestoreState.Preview)?.staged
        val driveFile = (s as? RestoreState.NeedPassword)?.input?.let { (it as? RestoreInput.DriveFile)?.file }
        if (staged != null || driveFile != null) scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            staged?.dir?.deleteRecursively()
            staged?.tempFile?.delete()
            driveFile?.delete()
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
    SttEngineId.ON_DEVICE -> "이 기기에서 전사(무료)"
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
                    GtButton("열기", {
                        val pwd = pw.toCharArray()
                        pw = ""
                        when (val input = s.input) {
                            is RestoreInput.FileUri -> c.fromFile(input.uri, pwd)
                            is RestoreInput.DriveFile -> c.fromDrive(input.file, pwd, input.driveAudio)
                        }
                    }, Modifier.fillMaxWidth(), enabled = pw.isNotEmpty())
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
                r.voiceNote?.let { Text(it) }
                Text("복원된 녹음은 자동으로 전사하거나 요약하지 않습니다. 원본 오디오는 이 기기에서 먼저 찾고" +
                    when {
                        !s.downloadAudio -> " 없으면 상세 화면에서 연결할 수 있습니다."
                        s.fromDrive -> ", 없으면 Wi‑Fi에서 Google Drive 백업에서 받습니다."
                        else -> ", 없으면 Wi‑Fi에서 PC 백업에서 받습니다."
                    },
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
    val fromPc = s.staged.fromPc != null
    val fromDrive = s.staged.fromDrive
    var revive by remember(s) { mutableStateOf(false) }
    var continueSet by remember(s) { mutableStateOf(DriveRestoreRules.showContinueSet(fromPc, p.emptyDevice)) }
    var importSettings by remember(s) { mutableStateOf(p.emptyDevice) }
    var downloadAudio by remember(s) {
        mutableStateOf(DriveRestoreRules.defaultDownloadAudio(fromPc, fromDrive, p.audio, s.staged.driveAudio))
    }
    GtBottomSheet({ c.dismiss() }, "복원 미리보기") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val stamp = m.createdAt.replace('T', ' ').removeSuffix("Z").take(16)
            Text(stamp + (m.device.name.takeIf { it.isNotBlank() }?.let { " · $it 에서 백업" } ?: ""), style = Gt.type.supporting)
            Text("가져올 녹음 ${p.toImport}개 · 이미 있는 녹음 ${p.existing}개 · 삭제 기록 ${p.tombstones}개")
            Text(DriveRestoreRules.audioLine(fromDrive, p.audio))
            if (p.locallyDeleted > 0) CheckRow("이 기기에서 삭제한 녹음 ${p.locallyDeleted}개도 되살리기", revive) { revive = it }
            if (DriveRestoreRules.showPcAudioOption(fromPc, p.audio)) CheckRow("PC에서 원본 오디오 받기 (Wi‑Fi에서만)", downloadAudio) { downloadAudio = it }
            if (DriveRestoreRules.showDriveAudioOption(fromDrive, s.staged.driveAudio)) {
                CheckRow("Google Drive에서 원본 오디오 받기 (Wi‑Fi에서만)", downloadAudio) { downloadAudio = it }
            }
            if (DriveRestoreRules.showContinueSet(fromPc, p.emptyDevice)) CheckRow("이 백업을 이어서 사용", continueSet, "이전 기기를 계속 쓴다면 끄세요") { continueSet = it }
            if (p.emptyDevice) {
                CheckRow("설정도 가져오기", importSettings, engineLabel(p.sttEngine)?.let { "전사 엔진: $it 으로 전송하는 데 동의합니다" }) { importSettings = it }
            }
            Text("API 키와 PC 연결은 보안을 위해 백업되지 않습니다. 복원한 녹음은 자동으로 처리되지 않습니다.", style = Gt.type.caption)
            GtButton("복원", {
                c.apply(s, revive, importSettings, continueSet, DriveRestoreRules.downloadAudioFor(downloadAudio, fromPc, fromDrive))
            }, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun CheckRow(text: String, checked: Boolean, note: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.toggleable(checked, role = Role.Checkbox, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, Modifier.padding(12.dp))
        Column {
            Text(text)
            note?.let { Text(it, style = Gt.type.caption) }
        }
    }
}


/** Shared "Google Drive에서 복원" archive picker (newest first, default highlighted). */
@Composable
fun DriveArchiveListSheet(
    archives: List<DriveFile>,
    ownDeviceId: String,
    onPick: (DriveFile) -> Unit,
    onDismiss: () -> Unit,
) {
    GtBottomSheet(onDismiss, "Google Drive에서 복원") {
        val sorted = archives.sortedByDescending { it.appProperties[io.github.stopthinkingman.kirok.data.backup.DriveBackup.APP_CREATED_MS]?.toLongOrNull() ?: 0L }
        if (sorted.isEmpty()) Text("Google Drive에 백업이 없습니다", Modifier.padding(16.dp))
        sorted.forEachIndexed { i, f ->
            val props = f.appProperties
            val own = props[io.github.stopthinkingman.kirok.data.backup.DriveBackup.APP_DEVICE] == ownDeviceId
            val title = (props[io.github.stopthinkingman.kirok.data.backup.DriveBackup.APP_DEVICE_NAME]?.takeIf { it.isNotBlank() } ?: "기기") +
                (if (own) " (이 기기)" else "") + if (i == 0) " · 최신" else ""
            val ms = props[io.github.stopthinkingman.kirok.data.backup.DriveBackup.APP_CREATED_MS]?.toLongOrNull()
            val ts = if (ms != null) {
                val t = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault())
                "%04d-%02d-%02d %02d:%02d".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
            } else f.createdTime.replace('T', ' ').removeSuffix("Z").take(16)
            val rec = props[io.github.stopthinkingman.kirok.data.backup.DriveBackup.APP_RECORDINGS] ?: "0"
            GtListRow(
                title,
                subtitle = "$ts · 녹음 ${rec}개",
                chevron = true,
                onClick = { onDismiss(); onPick(f) },
            )
        }
    }
}

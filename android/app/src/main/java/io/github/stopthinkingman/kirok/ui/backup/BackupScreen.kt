@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.stopthinkingman.kirok.ui.backup

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.stopthinkingman.kirok.KirokApp
import io.github.stopthinkingman.kirok.data.backup.BackupCrypto
import io.github.stopthinkingman.kirok.data.backup.BackupEncryption
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupRunner
import io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy
import io.github.stopthinkingman.kirok.data.backup.DriveBackup
import io.github.stopthinkingman.kirok.data.gdrive.TokenResult
import io.github.stopthinkingman.kirok.data.gdrive.consentFailureReason
import io.github.stopthinkingman.kirok.data.library.DriveReadable
import io.github.stopthinkingman.kirok.data.library.ReadableRunner
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveAuthIssue
import io.github.stopthinkingman.kirok.network.gdrive.DriveClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveErrors
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.components.GtBanner
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtTextField
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.ui.settings.BackupGroups
import io.github.stopthinkingman.kirok.ui.settings.SettingsGroup
import io.github.stopthinkingman.kirok.ui.settings.SettingsPage
import io.github.stopthinkingman.kirok.ui.settings.SettingsRow
import io.github.stopthinkingman.kirok.ui.settings.SettingsSwitchRow
import io.github.stopthinkingman.kirok.worker.BackupWorker
import io.github.stopthinkingman.kirok.worker.DriveBackupWorker
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings > 백업 (BACKUP_PLAN §6.2). Numbers and states only; no internal terms. [onBack] is null in the right pane. */
@Composable
fun BackupScreen(settings: AppSettings, onBack: (() -> Unit)?) {
    val context = LocalContext.current
    val g = context.graph
    val repo = g.settings
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    fun say(text: String) { scope.launch { messages.showSnackbar(text) } }
    val restore = rememberRestoreController()
    RestoreUi(restore)
    val audioEstimate by androidx.compose.runtime.produceState<Long?>(null) { value = withContext(Dispatchers.IO) { runCatching { g.backup.audioBytes() }.getOrNull() } }

    var intro by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    var fileSheet by remember { mutableStateOf(false) }
    var folderPassword by remember { mutableStateOf<Uri?>(null) }
    var pcSets by remember { mutableStateOf<BackupClient.Listing?>(null) }
    var deleteOwn by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var interrupted by remember { mutableStateOf((context.applicationContext as KirokApp).restoreInterrupted) }

    // ---- Google Drive backup (GDRIVE_BACKUP_PLAN §4.6)
    val gmsAvailable = remember {
        GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }
    var driveIntro by remember { mutableStateOf(false) }
    var driveIntroAction by remember { mutableStateOf<String?>(null) }
    var drivePasswordAction by remember { mutableStateOf<String?>(null) }
    var drivePlainConfirm by remember { mutableStateOf(false) }
    var driveDeleteSheet by remember { mutableStateOf(false) }
    var driveDeleteKind by remember { mutableStateOf<String?>(null) }
    var driveDisconnectConfirm by remember { mutableStateOf(false) }
    var driveEmptyConfirm by remember { mutableStateOf(false) }
    var driveArchives by remember { mutableStateOf<List<DriveFile>?>(null) }

    suspend fun readDriveAccount() {
        val res = withContext(Dispatchers.IO) {
            runCatching { DriveClient(g.http, g.driveAuth).account() }
        }
        val email = res.getOrNull()
        val err = res.exceptionOrNull()
        when {
            !email.isNullOrBlank() -> {
                repo.setGdriveAccount(email)
                repo.setGdriveNeedsReconnect(false)
                say("Google Drive를 연결했습니다")
            }
            // Auth setup errors keep their Play services status code (e.g. "인증 설정 오류 (코드 10)").
            err is DriveException.Unavailable -> say(DriveErrors.connectMessageKo(err.reason))
            err is DriveException.NeedsReconnect || err is DriveException.Api || err is DriveException.Offline ->
                say(DriveErrors.messageKo(err))
            else -> say("Google Drive 계정을 확인하지 못했습니다")
        }
    }

    val authLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val failure = consentFailureReason(context, r.resultCode, r.data)
        when {
            failure == null -> scope.launch { readDriveAccount() }
            DriveErrors.classifyAuth(failure) is DriveAuthIssue.Canceled -> Unit // the user closed the consent screen
            else -> say(DriveErrors.connectMessageKo(failure))
        }
    }

    suspend fun authorizeDrive() {
        when (val t = g.driveAuth.token()) {
            is TokenResult.Ok -> readDriveAccount()
            is TokenResult.NeedsUser -> {
                val pi = t.intent
                if (pi != null) {
                    runCatching { authLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) }
                        .onFailure { say("Google Drive 연결 화면을 열지 못했습니다") }
                } else {
                    say("Google Drive 연결이 필요합니다")
                }
            }
            is TokenResult.Unavailable -> say(DriveErrors.connectMessageKo(t.reason))
        }
    }

    fun requestEnableDrive() {
        if (settings.backupKeyStored && settings.backupKey.isEmpty()) {
            // A stored key could not be decrypted: re-enter the password (never a silent plaintext fallback).
            drivePasswordAction = "enable"
        } else if (settings.backupKeyStored || settings.gdrivePlainOk) {
            scope.launch {
                repo.setGdriveEnabled(true)
                WorkScheduler.enqueueDriveBackup(context)
                say("Google Drive 자동 백업을 켰습니다")
            }
        } else {
            drivePasswordAction = "enable"
        }
    }

    // ---- readable files (WEB_LIBRARY_PLAN §7)
    var readableAsk by remember { mutableStateOf<ReadableRunner.Where?>(null) }
    var readableOff by remember { mutableStateOf<ReadableRunner.Where?>(null) }
    /** Switched off by a new backup password: what is there is not encrypted. */
    var readableLeft by remember { mutableStateOf<List<ReadableRunner.Where>>(emptyList()) }
    fun turnReadable(where: ReadableRunner.Where, on: Boolean) = scope.launch {
        repo.setReadable(where, on)
        if (on) when (where) {
            ReadableRunner.Where.PC -> WorkScheduler.enqueueBackup(context)
            ReadableRunner.Where.DRIVE -> if (settings.gdriveBackupActive) WorkScheduler.enqueueDriveBackup(context)
            ReadableRunner.Where.FOLDER -> Unit
        }
    }
    fun clearReadable(places: List<ReadableRunner.Where>) = (context.applicationContext as KirokApp).appScope.launch {
        val failed = places.count { runCatching { g.readable.clear(it) }.isFailure }
        say(if (failed == 0) "읽기용 파일을 지웠습니다" else "읽기용 파일을 모두 지우지 못했습니다")
    }
    readableAsk?.let { where ->
        GtConfirmDialog("읽기용 파일을 켤까요?", "읽기용 파일은 백업 암호로 암호화되지 않습니다.", "켜기",
            { readableAsk = null; turnReadable(where, true) }, { readableAsk = null }, icon = GtIcons.description, destructive = false)
    }
    readableOff?.let { where ->
        GtBottomSheet({ readableOff = null }, "읽기용 파일 끄기") {
            GtListRow("끄고 만든 파일 지우기", titleColor = Gt.colors.error, onClick = {
                readableOff = null
                scope.launch { turnReadable(where, false).join(); clearReadable(listOf(where)) }
            })
            GtListRow("끄기만", subtitle = "만든 파일은 남습니다", onClick = { readableOff = null; turnReadable(where, false) })
        }
    }
    if (readableLeft.isNotEmpty()) GtConfirmDialog("읽기용 파일도 지울까요?", "암호화되지 않는 파일이라 이제 만들지 않습니다.", "지우기",
        { clearReadable(readableLeft); readableLeft = emptyList() }, { readableLeft = emptyList() }, destructive = true)
    /** [folder]: the folder is the same as before, so its files are still ours to delete. */
    suspend fun storeKey(encoded: String?, folder: Boolean = true) {
        val before = repo.current()
        repo.setBackupKey(encoded)
        val after = repo.current()
        readableLeft = listOfNotNull(
            ReadableRunner.Where.DRIVE.takeIf { before.gdriveConnected && before.gdriveLastOkMs > 0 && before.readableDriveOn && !after.readableDriveOn },
            ReadableRunner.Where.FOLDER.takeIf { folder && before.backupSafTree != null && before.readableFolderOn && !after.readableFolderOn },
        )
    }
    val readableRow: @Composable (ReadableRunner.Where, Boolean) -> Unit = { where, on ->
        val old = where == ReadableRunner.Where.PC && !settings.bridgeCapabilities.readable
        SettingsSwitchRow("읽기용 파일(.md·HTML)", on && !old, { v ->
            if (!v) readableOff = where
            else if (settings.backupKeyStored && where != ReadableRunner.Where.PC) readableAsk = where
            else turnReadable(where, true)
        }, enabled = !old, subtitle = if (old) io.github.stopthinkingman.kirok.ui.settings.BRIDGE_TOO_OLD else "앱 없이 읽는 사본 · 암호화 안 됨")
    }
    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val n = withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "w")!!.use { g.readable.zip(it) } }
                say("읽기용 파일을 저장했습니다 · 녹음 ${n}개")
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                say((e as? BackupException)?.message ?: "읽기용 파일을 저장하지 못했습니다")
            } finally { busy = false }
        }
    }

    val driveInfos by remember { WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WorkScheduler.GDRIVE_BACKUP) }.collectAsState(initial = null)
    var driveHandled by remember { mutableStateOf<Set<java.util.UUID>?>(null) }
    LaunchedEffect(driveInfos) {
        val list = driveInfos ?: return@LaunchedEffect
        val before = driveHandled
        if (before == null) { driveHandled = list.map { it.id }.toSet(); return@LaunchedEffect }
        for (info in list) {
            if (!info.state.isFinished || info.id in before) continue
            driveHandled = driveHandled.orEmpty() + info.id
            val out = info.outputData
            when (out.getString(DriveBackupWorker.KEY_RESULT)) {
                DriveBackupWorker.RESULT_DONE -> {
                    val audio = out.getInt(DriveBackupWorker.KEY_AUDIO, 0)
                    say("Google Drive 백업 완료 · 녹음 ${out.getInt(DriveBackupWorker.KEY_CURRENT, 0)}개" + (if (audio > 0) " · 오디오 ${audio}개" else "") + readableNote(out.getString(BackupWorker.KEY_READABLE)))
                }
                DriveBackupWorker.RESULT_HELD -> say("Wi‑Fi에 연결되면 Google Drive에 백업합니다")
                DriveBackupWorker.RESULT_EMPTY -> driveEmptyConfirm = true
                DriveBackupWorker.RESULT_UNAVAILABLE -> say(DriveErrors.connectMessageKo(out.getString(DriveBackupWorker.KEY_REASON).orEmpty()))
                DriveBackupWorker.RESULT_NEEDS_PASSWORD -> { drivePasswordAction = "set"; say("Google Drive 백업 암호를 설정해 주세요") }
                DriveBackupWorker.RESULT_NEEDS_RECONNECT -> say("Google Drive 연결이 필요합니다")
                DriveBackupWorker.RESULT_QUOTA -> say("Google Drive 저장 공간이 부족합니다")
                DriveBackupWorker.RESULT_ERROR -> say(out.getString(DriveBackupWorker.KEY_MESSAGE) ?: "Google Drive에 백업하지 못했습니다")
                null -> if (info.state == WorkInfo.State.FAILED) say("Google Drive에 백업하지 못했습니다")
            }
        }
    }

    // "지금 백업" results come back through the unique work (confirm prompts for an empty / shrunk snapshot).
    val infos by remember { WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WorkScheduler.BACKUP) }.collectAsState(initial = null)
    // Results already there when the screen opened (the first real emission, empty included) are not announced.
    var handled by remember { mutableStateOf<Set<java.util.UUID>?>(null) }
    LaunchedEffect(infos) {
        val list = infos ?: return@LaunchedEffect
        val before = handled
        if (before == null) { handled = list.map { it.id }.toSet(); return@LaunchedEffect }
        for (info in list) {
            if (!info.state.isFinished || info.id in before) continue
            handled = handled.orEmpty() + info.id
            val out = info.outputData
            when (out.getString(BackupWorker.KEY_RESULT)) {
                BackupWorker.RESULT_DONE -> say("PC 백업 완료 · 녹음 ${out.getInt(BackupWorker.KEY_CURRENT, 0)}개" + readableNote(out.getString(BackupWorker.KEY_READABLE)))
                BackupWorker.RESULT_HELD -> say("Wi‑Fi에 연결되면 백업합니다")
                BackupWorker.RESULT_EMPTY -> confirm = "이 기기에 녹음이 없습니다" to "PC에 있는 이전 백업 대신 빈 기록을 백업할까요? 이전 백업은 보존 개수만큼 남습니다."
                BackupWorker.RESULT_SHRINK -> confirm = "녹음이 크게 줄었습니다" to
                    "이전 백업 ${out.getInt(BackupWorker.KEY_PREVIOUS, 0)}개 → 지금 ${out.getInt(BackupWorker.KEY_CURRENT, 0)}개. 그래도 백업할까요?"
                BackupWorker.RESULT_ERROR -> say(out.getString(BackupWorker.KEY_MESSAGE) ?: "백업하지 못했습니다")
                null -> if (info.state == WorkInfo.State.FAILED) say("백업하지 못했습니다")
            }
        }
    }

    confirm?.let { (title, body) ->
        GtConfirmDialog(title, body, "그래도 백업", {
            confirm = null
            WorkScheduler.enqueueBackup(context, manual = true, confirmed = true)
        }, { confirm = null }, destructive = false)
    }
    if (intro) GtConfirmDialog(
        "PC 백업을 켤까요?",
        "전사문·요약·메모·태그·사진(선택)·통화 녹음 기록까지 모두 내 PC의 브리지에 저장됩니다. API 키와 PC 연결 정보는 보내지 않습니다. " +
            "이 기기에서 삭제한 녹음은 다음 백업부터 PC 백업에서도 삭제로 기록됩니다.",
        "켜기", {
            intro = false
            scope.launch { repo.setBackupPcIntroShown(); repo.setBackupPcEnabled(true); WorkScheduler.enqueueBackup(context) }
        }, { intro = false }, destructive = false,
    )
    if (deleteOwn) GtConfirmDialog("이 기기의 PC 백업을 삭제할까요?", "PC에 저장된 이 기기의 백업이 모두 삭제됩니다. 이 기기의 기록은 그대로입니다.", "삭제", {
        deleteOwn = false
        scope.launch {
            val s = repo.current()
            runCatching { g.backup.client(s).deleteSet(s.backupDeviceId ?: return@launch) }
                .onSuccess { say("PC 백업을 삭제했습니다") }.onFailure { say(BackupClient.messageKo(it)) }
        }
    }, { deleteOwn = false })

    if (driveIntro) GtConfirmDialog(
        "Google Drive 백업을 켤까요?",
        "전사문·요약·메모·태그·사진(선택)·통화 녹음 기록까지 모두 내 Google Drive의 'Kirok 백업' 폴더에 저장됩니다. " +
            "API 키와 PC 연결 정보는 보내지 않습니다. 폴더는 내 Google 드라이브에 보입니다. " +
            "암호를 설정하지 않으면 평문으로 저장되고, 암호를 잊으면 복구할 수 없습니다.",
        "계속", {
            driveIntro = false
            val action = driveIntroAction
            driveIntroAction = null
            scope.launch {
                repo.setGdriveIntroShown()
                if (action == "connect") authorizeDrive() else requestEnableDrive()
            }
        }, { driveIntro = false; driveIntroAction = null }, destructive = false,
    )
    if (drivePlainConfirm) GtConfirmDialog(
        "암호 없이 백업할까요?",
        "Google Drive에 암호화하지 않은 평문으로 저장됩니다. 전화 녹음 기록이 들어 있으므로 암호 설정을 권장합니다. " +
            "언제든 설정에서 암호를 설정할 수 있습니다.",
        "암호 없이 계속", {
            drivePlainConfirm = false
            scope.launch {
                repo.setGdrivePlainOk(true)
                repo.setGdriveEnabled(true)
                WorkScheduler.enqueueDriveBackup(context)
                say("Google Drive 자동 백업을 켰습니다")
            }
        }, { drivePlainConfirm = false }, destructive = false,
    )
    if (driveEmptyConfirm) GtConfirmDialog(
        "이 기기에 녹음이 없습니다",
        "Google Drive에 있는 이전 백업 대신 빈 기록을 백업할까요? 이전 백업은 보존 개수만큼 남습니다.",
        "그래도 백업", {
            driveEmptyConfirm = false
            WorkScheduler.enqueueDriveBackup(context, manual = true, confirmed = true)
        }, { driveEmptyConfirm = false }, destructive = false,
    )
    if (driveDisconnectConfirm) GtConfirmDialog(
        "Google Drive 연결을 해제할까요?",
        "이 기기에 저장된 Google Drive 연결 정보만 지웁니다. Google Drive에 있는 백업 파일은 지워지지 않습니다.",
        "연결 해제", {
            driveDisconnectConfirm = false
            scope.launch {
                runCatching { g.driveAuth.disconnect() }
                repo.clearGdriveState()
                WorkScheduler.cancelDriveBackup(context)
                // Not of this screen: it waits until an upload that is on its way has stopped.
                (context.applicationContext as io.github.stopthinkingman.kirok.KirokApp).appScope.launch { runCatching { g.backup.forgetDrive() } }
                say("Google Drive 연결을 해제했습니다")
            }
        }, { driveDisconnectConfirm = false },
    )
    driveDeleteKind?.let { kind ->
        GtConfirmDialog(
            if (kind == "own") "이 기기의 Google Drive 백업을 삭제할까요?" else "Google Drive 백업을 모두 삭제할까요?",
            if (kind == "own") "Google Drive에 있는 이 기기의 기록 백업과 읽기용 파일을 지웁니다. 다른 기기의 백업과 원본 오디오는 그대로입니다."
            else "Google Drive의 'Kirok 백업' 폴더에 있는 모든 기록 백업과 읽기용 파일, 원본 오디오를 지웁니다. 이 작업은 되돌릴 수 없습니다.",
            "삭제", {
                driveDeleteKind = null
                scope.launch {
                    try {
                        val s = repo.current()
                        val client = DriveClient(g.http, g.driveAuth)
                        val failed = withContext(Dispatchers.IO) {
                            if (kind == "own") {
                                val mine = (client.list(DriveBackup.ARCHIVE_Q) + client.list(DriveReadable.FILE_Q)).filter { it.appProperties[DriveBackup.APP_DEVICE] == s.backupDeviceId }
                                DriveBackup.deleteEach(mine.map { it.id }) { client.delete(it) }
                            } else {
                                val all = client.list(DriveBackup.ARCHIVE_Q) + client.list(DriveBackup.AUDIO_Q) +
                                    client.list(DriveBackup.AUDIO_ROOT_Q) + client.list(DriveReadable.FILE_Q) + client.list(DriveReadable.FOLDER_Q) +
                                    client.list(DriveBackup.ROOT_Q)
                                DriveBackup.deleteEach(all.map { it.id }) { client.delete(it) }
                            }
                        }
                        if (failed > 0) {
                            say("Google Drive 백업 ${failed}개를 지우지 못했습니다. 잠시 후 다시 시도해 주세요")
                            return@launch
                        }
                        if (kind != "own") repo.setGdriveFolderId(null)
                        say(if (kind == "own") "이 기기의 Google Drive 백업을 삭제했습니다" else "Google Drive 백업을 삭제했습니다")
                    } catch (e: Exception) {
                        say(DriveErrors.messageKo(e))
                    }
                }
            }, { driveDeleteKind = null }, destructive = true,
        )
    }
    drivePasswordAction?.let { action ->
        PasswordSheet(
            title = "Google Drive 백업 암호",
            note = "Google Drive에 저장되는 백업을 암호로 보호합니다. 이 기기에만 저장되고, 암호를 잊으면 복원할 수 없습니다.",
            onDismiss = { drivePasswordAction = null },
        ) { password ->
            drivePasswordAction = null
            if (password != null) {
                scope.launch {
                    val key = withContext(Dispatchers.Default) { BackupCrypto.newKey(password) }
                    password.fill(' ')
                    storeKey(key.encode())
                    repo.setGdrivePlainOk(false)
                    if (action == "enable") {
                        repo.setGdriveEnabled(true)
                        WorkScheduler.enqueueDriveBackup(context)
                    }
                    say("Google Drive 백업 암호를 설정했습니다")
                }
            } else if (action == "enable") {
                if (settings.backupKeyStored) say("암호를 다시 입력해 주세요")
                else drivePlainConfirm = true
            }
        }
    }

    // ---- file backup: password (suggested) → where to save
    // The key stays in memory only; the intent to encrypt survives re-creation while the file picker is open, so a lost
    // key stops the save (password asked again) instead of writing a plaintext file.
    var pendingKey by remember { mutableStateOf<BackupCrypto.Keyed?>(null) }
    var pendingEncrypt by rememberSaveable { mutableStateOf(false) }
    var includeAudio by rememberSaveable { mutableStateOf(false) }
    // Null: not touched, so it follows the password ([BackupSettingsPolicy.voiceInFile]).
    var voiceChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var pendingVoice by rememberSaveable { mutableStateOf(false) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val key = pendingKey
        val encrypt = pendingEncrypt
        pendingKey = null
        pendingEncrypt = false
        if (uri == null) return@rememberLauncherForActivityResult
        if (encrypt && key == null) {
            // The picker already created an empty file: remove it, write nothing.
            scope.launch(Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) } }
            say(BackupException.KeyLost().message!!)
            fileSheet = true
            return@rememberLauncherForActivityResult
        }
        busy = true
        scope.launch {
            try {
                val n = withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "w")!!.use { g.backup.writeArchive(it, encrypt, key, includeAudio, pendingVoice).recordings } }
                say("백업 파일을 만들었습니다 · 녹음 ${n}개")
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                say((e as? BackupException)?.message ?: "백업 파일을 만들지 못했습니다")
            } finally { busy = false }
        }
    }
    if (fileSheet) PasswordSheet(
        title = "백업 파일 만들기",
        note = "클라우드에 올릴 파일이라면 암호를 권장합니다. 암호를 잊으면 복원할 방법이 없습니다.",
        audioToggle = true, includeAudio = includeAudio, onAudio = { includeAudio = it },
        audioBytes = audioEstimate ?: 0L,
        voiceToggle = true, voiceChoice = voiceChoice, onVoice = { voiceChoice = it },
        onDismiss = { fileSheet = false; voiceChoice = null },
    ) { password ->
        fileSheet = false
        pendingVoice = BackupSettingsPolicy.voiceInFile(voiceChoice, password != null)
        voiceChoice = null
        pendingEncrypt = password != null
        scope.launch {
            pendingKey = password?.let { withContext(Dispatchers.Default) { BackupCrypto.newKey(it) } }
            password?.fill(' ')
            create.launch(BackupRunner.fileName(System.currentTimeMillis(), pendingEncrypt))
        }
    }

    // ---- folder: grant → probe write → optional password (stored as a device-bound derived key)
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    val parent = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
                    val probe = DocumentsContract.createDocument(context.contentResolver, parent, "application/octet-stream", "kirok-test.tmp")!!
                    DocumentsContract.deleteDocument(context.contentResolver, probe)
                }.isSuccess
            }
            if (!ok) {
                runCatching { context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                say("이 위치는 폴더 지정을 지원하지 않습니다. 파일로 백업을 사용해 주세요")
            } else folderPassword = uri
        }
    }
    folderPassword?.let { uri ->
        PasswordSheet(
            title = "백업 폴더 암호",
            note = "암호는 이 기기에만 저장됩니다. 다른 기기에서 복원할 때 필요합니다.",
            onDismiss = { folderPassword = null },
        ) { password ->
            folderPassword = null
            scope.launch {
                val key = password?.let { withContext(Dispatchers.Default) { BackupCrypto.newKey(it) } }
                password?.fill(' ')
                settings.backupSafTree?.takeIf { it != uri.toString() }?.let { old ->
                    runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                }
                repo.setBackupSafTree(uri.toString())
                storeKey(key?.encode(), folder = settings.backupSafTree == uri.toString())
                say("백업 폴더를 지정했습니다")
            }
        }
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(restore::fromFile) }

    pcSets?.let { listing ->
        GtBottomSheet({ pcSets = null }, "PC에서 복원") {
            if (listing.sets.isEmpty()) Text("PC에 백업이 없습니다", Modifier.padding(16.dp))
            listing.sets.forEach { set ->
                val own = set.deviceId == settings.backupDeviceId
                set.snapshots.take(5).forEachIndexed { i, snap ->
                    GtListRow(
                        (set.deviceName.ifBlank { "기기" }) + (if (own) " (이 기기)" else "") + if (i == 0) " · 최신" else "",
                        subtitle = "${snap.createdAt.replace('T', ' ').removeSuffix("Z").take(16)} · 녹음 ${snap.recordings}개" +
                            if (snap.audio > 0) " · 오디오 ${snap.audio}개" else "",
                        chevron = true, onClick = { pcSets = null; restore.fromPc(set.deviceId, snap.id) },
                    )
                }
            }
        }
    }

    SettingsPage("백업", onBack, messages) {
        if (interrupted) {
            GtBanner("복원이 중단되었습니다. 다시 시도해 주세요", tone = Tone.WARNING)
            LaunchedEffect(Unit) { (context.applicationContext as KirokApp).restoreInterrupted = false }
        }
        val caps = settings.bridgeCapabilities
        val pcAvailable = settings.bridgeConfigured && caps.backup
        if (!gmsAvailable) {
            SettingsGroup(header = BackupGroups.DRIVE) {
                SettingsRow(
                    "Google Drive 백업",
                    subtitle = "Google Play 서비스가 없어 쓸 수 없습니다. 파일 백업을 사용해 주세요",
                    enabled = false,
                )
            }
        } else SettingsGroup(
            header = BackupGroups.DRIVE,
            footer = "녹음이 바뀌면 최대 1시간에 한 번 내 Drive의 'Kirok 백업' 폴더에 저장합니다.",
        ) {
            val driveReconnect = settings.gdriveConnected && settings.gdriveNeedsReconnect
            SettingsRow(
                "Google Drive 백업",
                subtitle = when {
                    driveReconnect -> "다시 연결이 필요합니다 · ${maskEmail(settings.gdriveAccount)}"
                    settings.gdriveConnected -> "연결됨 · ${maskEmail(settings.gdriveAccount)}"
                    else -> "연결하면 백업과 복원을 쓸 수 있습니다"
                },
                value = when {
                    !settings.gdriveConnected -> "연결"
                    driveReconnect -> "다시 연결"
                    else -> null
                },
                chevron = !settings.gdriveConnected || driveReconnect,
                onClick = if (!settings.gdriveConnected || driveReconnect) {
                    {
                        if (!settings.gdriveConnected && !settings.gdriveIntroShown) { driveIntroAction = "connect"; driveIntro = true }
                        else scope.launch { authorizeDrive() }
                    }
                } else null,
            )
            if (settings.gdriveConnected) {
                SettingsSwitchRow("자동 백업", settings.gdriveEnabled, { on ->
                    if (!on) scope.launch { repo.setGdriveEnabled(false) }
                    else if (!settings.gdriveIntroShown) { driveIntroAction = "enable"; driveIntro = true }
                    else requestEnableDrive()
                }, subtitle = lastDriveBackupText(settings))
                SettingsSwitchRow(
                    "Drive에 원본 오디오도 백업", settings.gdriveAudio,
                    { scope.launch { repo.setGdriveAudio(it); if (it && settings.gdriveBackupActive) WorkScheduler.enqueueDriveBackup(context) } },
                    subtitle = "Wi‑Fi에서만" + (audioEstimate?.let { " · 예상 ${Formatter.formatShortFileSize(context, it)}" } ?: "") + " · Drive 용량 사용",
                )
                SettingsSwitchRow("음성 지문 포함", settings.gdriveVoice, { scope.launch { repo.setGdriveVoice(it) } })
                SettingsRow(
                    "백업 암호",
                    subtitle = when {
                        !settings.backupKeyStored -> "설정 권장"
                        settings.backupKey.isEmpty() -> "암호를 다시 입력해 주세요"
                        else -> "설정됨"
                    },
                    chevron = true,
                    onClick = { drivePasswordAction = "set" },
                )
                readableRow(ReadableRunner.Where.DRIVE, settings.readableDriveOn)
                SettingsRow("Drive에 지금 백업", onClick = {
                    WorkScheduler.enqueueDriveBackup(context, manual = true)
                    say("Google Drive 백업을 시작합니다")
                })
                SettingsRow("Google Drive에서 복원", subtitle = "기기·시점 선택", chevron = true, onClick = {
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { DriveClient(g.http, g.driveAuth).list(DriveBackup.ARCHIVE_Q) } }
                            .onSuccess { driveArchives = it }
                            .onFailure { say(DriveErrors.messageKo(it)) }
                    }
                })
                SettingsRow("Drive 백업 삭제", subtitle = "이 기기의 백업 / 전체", chevron = true, onClick = { driveDeleteSheet = true })
                SettingsRow("연결 해제", titleColor = Gt.colors.error, onClick = { driveDisconnectConfirm = true })
            }
        }
        SettingsGroup(
            header = BackupGroups.PC,
            footer = when {
                !settings.bridgeConfigured -> "PC 브리지를 먼저 연결해 주세요."
                !caps.backup -> "PC 브리지에서 백업을 켜 주세요(config.yaml의 backup.enabled). kirok-bridge 0.5.0 이상이 필요합니다."
                else -> "녹음이 바뀌면 몇 분 안에 PC로 백업합니다. Wi‑Fi 전용 설정을 따릅니다."
            },
        ) {
            SettingsSwitchRow("PC 백업", settings.backupPcEnabled && pcAvailable, { on ->
                if (on && !settings.backupPcIntroShown) intro = true
                else scope.launch { repo.setBackupPcEnabled(on); if (on) WorkScheduler.enqueueBackup(context) }
            }, subtitle = lastBackupText(context, settings), enabled = pcAvailable)
            if (settings.backupPcEnabled && pcAvailable) {
                SettingsSwitchRow("PC에 원본 오디오도 백업", settings.backupAudio && caps.backupAudio,
                    { scope.launch { repo.setBackupAudio(it); if (it) WorkScheduler.enqueueBackup(context) } }, enabled = caps.backupAudio,
                    subtitle = if (caps.backupAudio) audioEstimate?.let { "예상 ${Formatter.formatShortFileSize(context, it)}" } ?: "계산 중…" else "PC 브리지에서 오디오 백업이 꺼져 있습니다")
                if (settings.backupAudio && caps.backupAudio) SettingsSwitchRow("오디오는 Wi‑Fi에서만", settings.backupAudioWifiOnly, { scope.launch { repo.setBackupAudioWifiOnly(it) } })
                readableRow(ReadableRunner.Where.PC, settings.readablePcOn)
                SettingsRow("PC에 지금 백업", onClick = { WorkScheduler.enqueueBackup(context, manual = true); say("백업을 시작합니다") })
            }
            if (pcAvailable && settings.backupDeviceId != null) SettingsRow("이 기기의 PC 백업 삭제", titleColor = Gt.colors.error, onClick = { deleteOwn = true })
        }
        SettingsGroup(header = BackupGroups.FILES, footer = "클라우드 앱이 파일을 올릴 때는 모바일 데이터를 쓸 수 있습니다.") {
            SettingsRow("백업 파일 만들기", subtitle = "암호 설정 권장", enabled = !busy, onClick = { fileSheet = true })
            SettingsRow("백업 폴더 지정", subtitle = settings.backupSafTree?.let {
                "지정됨" + when {
                    !settings.backupKeyStored -> ""
                    settings.backupKey.isEmpty() -> " · 암호를 다시 입력해 주세요"
                    else -> " · 암호"
                }
            } ?: "지정하면 한 번 눌러 백업합니다",
                chevron = true, onClick = { tree.launch(null) })
            if (settings.backupSafTree != null) readableRow(ReadableRunner.Where.FOLDER, settings.readableFolderOn)
            if (settings.backupSafTree != null) SettingsRow("폴더에 지금 백업", enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    runCatching { g.backup.backupToFolder(includeAudio = false) }
                        .onSuccess { say("폴더에 백업했습니다 · 녹음 ${it}개" + readableNote(g.readable.run(ReadableRunner.Where.FOLDER, manual = true).name)) }
                        .onFailure {
                            say((it as? BackupException)?.message ?: "폴더에 백업하지 못했습니다")
                            // The saved key no longer decrypts: ask for the password again (nothing was written).
                            if (it is BackupException.KeyLost) settings.backupSafTree?.let { t -> folderPassword = Uri.parse(t) }
                        }
                    busy = false
                }
            })
            SettingsRow("읽기용 파일 저장(.zip)", subtitle = "앱 없이 읽는 사본 · 암호화 안 됨", enabled = !busy, onClick = {
                saveZip.launch("Kirok-읽기용-${java.time.LocalDate.now().toString().replace("-", "")}.zip")
            })
        }
        SettingsGroup(header = BackupGroups.CONTENT, footer = "PC 백업과 파일·폴더 백업에 모두 적용됩니다.") {
            SettingsSwitchRow("첨부 사진도 백업", settings.backupPhotos, { on ->
                scope.launch { repo.setBackupPhotos(on); if (settings.pcBackupActive) WorkScheduler.enqueueBackup(context) }
            })
        }
        SettingsGroup(header = BackupGroups.RESTORE, footer = "이 기기의 기록은 지워지지 않습니다. 복원한 녹음은 자동으로 처리하지 않습니다.") {
            SettingsRow("PC에서 복원", subtitle = "기기·시점 선택", enabled = pcAvailable, chevron = true, onClick = {
                scope.launch {
                    runCatching { g.backup.client(repo.current()).list() }
                        .onSuccess { pcSets = it }.onFailure { say(BackupClient.messageKo(it)) }
                }
            })
            SettingsRow("파일에서 복원", chevron = true, onClick = { open.launch(arrayOf("*/*")) })
        }
        driveArchives?.let { list ->
            DriveArchiveListSheet(list, settings.backupDeviceId, onPick = { restore.fromDriveArchive(it) }, onDismiss = { driveArchives = null })
        }
        if (driveDeleteSheet) GtBottomSheet({ driveDeleteSheet = false }, "Drive 백업 삭제") {
            GtListRow(
                "이 기기의 백업 삭제",
                subtitle = "이 기기의 기록 백업만 지웁니다. 원본 오디오는 남습니다",
                chevron = true,
                onClick = { driveDeleteSheet = false; driveDeleteKind = "own" },
            )
            GtListRow(
                "Google Drive 백업 전체 삭제",
                subtitle = "모든 기기의 기록 백업과 원본 오디오를 지웁니다",
                titleColor = Gt.colors.error,
                chevron = true,
                onClick = { driveDeleteSheet = false; driveDeleteKind = "all" },
            )
        }
    }
}

private fun readableNote(outcome: String?): String = if (outcome == ReadableRunner.Outcome.FAILED.name) " · 읽기용 파일은 저장하지 못했습니다" else ""

private fun lastBackupText(context: android.content.Context, s: AppSettings): String = when {
    s.backupLastOkMs > 0 -> "마지막 백업 " + DateUtils.getRelativeTimeSpanString(s.backupLastOkMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
    else -> "아직 백업하지 않았습니다"
}

private fun lastDriveBackupText(s: AppSettings): String = when {
    s.gdriveLastOkMs > 0 -> "마지막 백업 " + DateUtils.getRelativeTimeSpanString(s.gdriveLastOkMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
    s.gdriveNeedsReconnect -> "Google Drive 연결이 필요합니다"
    else -> "아직 백업하지 않았습니다"
}

internal fun maskEmail(email: String): String {
    val at = email.indexOf('@')
    if (at <= 0) return "Google 계정"
    return email.first() + "***" + email.substring(at)
}

/** Password suggested, skippable (D-2). Min 8 characters, typed twice; forgetting it cannot be undone. */
@Composable
private fun PasswordSheet(
    title: String,
    note: String,
    audioToggle: Boolean = false,
    includeAudio: Boolean = false,
    onAudio: (Boolean) -> Unit = {},
    audioBytes: Long = 0,
    voiceToggle: Boolean = false,
    voiceChoice: Boolean? = null,
    onVoice: (Boolean) -> Unit = {},
    onDismiss: () -> Unit,
    onDone: (CharArray?) -> Unit,
) {
    val context = LocalContext.current
    var pw by remember { mutableStateOf("") }
    var pw2 by remember { mutableStateOf("") }
    var understood by remember { mutableStateOf(false) }
    GtBottomSheet(onDismiss, title) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(note, style = Gt.type.caption)
            GtTextField(pw, { pw = it }, label = "암호 (8자 이상)", visualTransformation = PasswordVisualTransformation(),
                supporting = if (pw.isNotEmpty()) strength(pw) else null)
            GtTextField(pw2, { pw2 = it }, label = "암호 확인", visualTransformation = PasswordVisualTransformation(),
                isError = pw2.isNotEmpty() && pw2 != pw)
            Row(Modifier.toggleable(understood, role = Role.Checkbox, onValueChange = { understood = it }), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(understood, null, Modifier.padding(12.dp))
                Text("암호를 잊으면 복원할 수 없다는 것을 이해했습니다")
            }
            if (audioToggle) Row(Modifier.toggleable(includeAudio, role = Role.Checkbox, onValueChange = onAudio), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(includeAudio, null, Modifier.padding(12.dp))
                Text("원본 오디오 포함 · 약 ${Formatter.formatShortFileSize(context, audioBytes)}")
            }
            if (voiceToggle) {
                val includeVoice = BackupSettingsPolicy.voiceInFile(voiceChoice, pw.isNotEmpty())
                Row(Modifier.toggleable(includeVoice, role = Role.Checkbox, onValueChange = onVoice), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(includeVoice, null, Modifier.padding(12.dp))
                    Text("음성 지문 포함 (화자 프로필·음성 샘플)")
                }
                Text(
                    "암호 없이 저장하면 음성 지문은 직접 체크한 경우에만 들어갑니다. 암호 없는 파일 속 음성 지문(생체 정보)은 파일을 가진 누구나 읽을 수 있습니다.",
                    style = Gt.type.caption, color = if (voiceChoice == true && pw.isEmpty()) Gt.colors.error else Color.Unspecified,
                )
            }
            val valid = pw.length >= BackupCrypto.MIN_PASSWORD && pw == pw2 && understood
            GtButton("암호로 보호", { onDone(pw.toCharArray()); pw = ""; pw2 = "" }, Modifier.fillMaxWidth(), enabled = valid)
            GtButton("암호 없이 계속", { onDone(null) }, Modifier.fillMaxWidth(), variant = ButtonVariant.Ghost)
        }
    }
}

private fun strength(pw: String): String {
    val kinds = listOf(pw.any(Char::isLowerCase), pw.any(Char::isUpperCase), pw.any(Char::isDigit), pw.any { !it.isLetterOrDigit() }).count { it }
    return when {
        pw.length < BackupCrypto.MIN_PASSWORD -> "너무 짧습니다"
        pw.length >= 14 && kinds >= 3 -> "강함"
        pw.length >= 10 && kinds >= 2 -> "보통"
        else -> "약함"
    }
}

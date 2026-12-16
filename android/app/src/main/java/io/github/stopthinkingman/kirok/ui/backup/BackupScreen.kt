@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.stopthinkingman.kirok.ui.backup

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.components.GtBackButton
import io.github.stopthinkingman.kirok.ui.components.GtBanner
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.components.GtListGroup
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtScaffold
import io.github.stopthinkingman.kirok.ui.components.GtSwitch
import io.github.stopthinkingman.kirok.ui.components.GtTextField
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.worker.BackupWorker
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings > 백업 및 복원 (BACKUP_PLAN §6.2). Numbers and states only; no internal terms. */
@Composable
fun BackupScreen(settings: AppSettings, onBack: () -> Unit) {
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
                BackupWorker.RESULT_DONE -> say("PC 백업 완료 · 녹음 ${out.getInt(BackupWorker.KEY_CURRENT, 0)}개")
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

    // ---- file backup: password (suggested) → where to save
    // The key stays in memory only; the intent to encrypt survives re-creation while the file picker is open, so a lost
    // key stops the save (password asked again) instead of writing a plaintext file.
    var pendingKey by remember { mutableStateOf<BackupCrypto.Keyed?>(null) }
    var pendingEncrypt by rememberSaveable { mutableStateOf(false) }
    var includeAudio by rememberSaveable { mutableStateOf(false) }
    var includeVoice by rememberSaveable { mutableStateOf(true) }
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
                val n = withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "w")!!.use { g.backup.writeArchive(it, encrypt, key, includeAudio, includeVoice) } }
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
        voiceToggle = true, includeVoice = includeVoice, onVoice = { includeVoice = it },
        onDismiss = { fileSheet = false },
    ) { password ->
        fileSheet = false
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
            note = "이 기기에만 저장되어 원탭 백업에 쓰입니다. 다른 기기에서 복원할 때는 암호를 다시 입력합니다.",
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
                repo.setBackupKey(key?.encode())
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

    GtScaffold("백업 및 복원", snackbarHostState = messages, navigationIcon = { GtBackButton(onBack) }) { padding ->
        Column(Modifier.padding(padding).gtContentWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            if (interrupted) {
                GtBanner("복원이 중단되었습니다. 다시 시도해 주세요", tone = Tone.WARNING)
                LaunchedEffect(Unit) { (context.applicationContext as KirokApp).restoreInterrupted = false }
            }
            val caps = settings.bridgeCapabilities
            val pcAvailable = settings.bridgeConfigured && caps.backup
            GtListGroup(
                title = "PC 백업",
                footer = when {
                    !settings.bridgeConfigured -> "PC 브리지를 먼저 연결해 주세요."
                    !caps.backup -> "PC 브리지에서 백업을 켜 주세요(config.yaml의 backup.enabled). kirok-bridge 0.5.0 이상이 필요합니다."
                    else -> "녹음이 끝나거나 바뀌면 몇 분 안에 PC로 백업합니다. Wi‑Fi 전용 설정을 따릅니다."
                },
            ) {
                GtListRow("PC 백업", subtitle = lastBackupText(context, settings)) {
                    GtSwitch(settings.backupPcEnabled && pcAvailable, { on ->
                        if (on && !settings.backupPcIntroShown) intro = true
                        else scope.launch { repo.setBackupPcEnabled(on); if (on) WorkScheduler.enqueueBackup(context) }
                    }, enabled = pcAvailable)
                }
                if (settings.backupPcEnabled && pcAvailable) {
                    GtListRow("원본 오디오도 백업", subtitle = if (caps.backupAudio) audioEstimate?.let { "예상 ${Formatter.formatShortFileSize(context, it)}" } ?: "계산 중…" else "PC 브리지에서 오디오 백업이 꺼져 있습니다") {
                        GtSwitch(settings.backupAudio && caps.backupAudio, { scope.launch { repo.setBackupAudio(it); if (it) WorkScheduler.enqueueBackup(context) } }, enabled = caps.backupAudio)
                    }
                    if (settings.backupAudio && caps.backupAudio) GtListRow("오디오는 Wi‑Fi에서만") {
                        GtSwitch(settings.backupAudioWifiOnly, { scope.launch { repo.setBackupAudioWifiOnly(it) } })
                    }
                    GtListRow("지금 백업", onClick = { WorkScheduler.enqueueBackup(context, manual = true); say("백업을 시작합니다") })
                }
            }
            GtListGroup(title = "백업 내용", footer = "PC 백업과 파일·폴더 백업에 모두 적용됩니다.") {
                GtListRow("첨부 사진도 백업") {
                    GtSwitch(settings.backupPhotos, { on ->
                        scope.launch { repo.setBackupPhotos(on); if (settings.pcBackupActive) WorkScheduler.enqueueBackup(context) }
                    })
                }
            }
            GtListGroup(title = "파일·폴더 백업", footer = "클라우드 앱이 파일을 올릴 때는 모바일 데이터를 쓸 수 있습니다.") {
                GtListRow("백업 파일 만들기", subtitle = "암호 설정 권장", enabled = !busy, onClick = { fileSheet = true })
                GtListRow("백업 폴더 지정", subtitle = settings.backupSafTree?.let {
                    "지정됨" + when {
                        !settings.backupKeyStored -> ""
                        settings.backupKey.isEmpty() -> " · 암호를 다시 입력해 주세요"
                        else -> " · 암호"
                    }
                } ?: "한 번 지정하면 원탭으로 백업",
                    chevron = true, onClick = { tree.launch(null) })
                if (settings.backupSafTree != null) GtListRow("폴더에 지금 백업", enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        runCatching { g.backup.backupToFolder(includeAudio = false) }
                            .onSuccess { say("폴더에 백업했습니다 · 녹음 ${it}개") }
                            .onFailure {
                                say((it as? BackupException)?.message ?: "폴더에 백업하지 못했습니다")
                                // The saved key no longer decrypts: ask for the password again (nothing was written).
                                if (it is BackupException.KeyLost) settings.backupSafTree?.let { t -> folderPassword = Uri.parse(t) }
                            }
                        busy = false
                    }
                })
            }
            GtListGroup(title = "복원", footer = "복원해도 이 기기의 기록은 지워지지 않습니다. 복원한 녹음은 자동으로 전사·요약하지 않습니다.") {
                GtListRow("PC에서 복원", subtitle = "기기·시점 선택", enabled = pcAvailable, chevron = true, onClick = {
                    scope.launch {
                        runCatching { g.backup.client(repo.current()).list() }
                            .onSuccess { pcSets = it }.onFailure { say(BackupClient.messageKo(it)) }
                    }
                })
                GtListRow("파일에서 복원", chevron = true, onClick = { open.launch(arrayOf("*/*")) })
            }
            if (pcAvailable && settings.backupDeviceId != null) GtListGroup(title = "PC 백업 삭제") {
                GtListRow("이 기기의 백업 삭제", titleColor = Gt.colors.error, onClick = { deleteOwn = true })
            }
        }
    }
}

private fun lastBackupText(context: android.content.Context, s: AppSettings): String = when {
    s.backupLastOkMs > 0 -> "마지막 백업 " + DateUtils.getRelativeTimeSpanString(s.backupLastOkMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
    else -> "아직 백업하지 않았습니다"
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
    includeVoice: Boolean = true,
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(understood, { understood = it })
                Text("암호를 잊으면 복원할 수 없다는 것을 이해했습니다")
            }
            if (audioToggle) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(includeAudio, onAudio)
                Text("원본 오디오 포함 · 약 ${Formatter.formatShortFileSize(context, audioBytes)}")
            }
            if (voiceToggle) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(includeVoice, onVoice)
                Text("음성 지문 포함 (화자 프로필·음성 샘플)")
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

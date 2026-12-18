@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.stopthinkingman.kirok.ui.backup

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.stopthinkingman.kirok.data.backup.DriveBackup
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveErrors
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtCard

/**
 * Onboarding RESTORE page (§6.2): after consent, permissions and the bridge. A PC restore needs the pairing first (the
 * token is never in a backup); without a bridge only "백업 파일에서 복원" is offered.
 */
@Composable
fun OnboardingRestoreStep(settings: AppSettings, onFinish: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val restore = rememberRestoreController()
    RestoreUi(restore)
    var driveArchives by remember { mutableStateOf<List<DriveFile>?>(null) }
    var found by remember { mutableStateOf<Pair<BackupClient.SetInfo, BackupClient.SnapshotInfo>?>(null) }
    var checked by remember { mutableStateOf(false) }
    val pc = settings.bridgeConfigured && settings.bridgeCapabilities.backup
    LaunchedEffect(pc) {
        if (!pc) { checked = true; return@LaunchedEffect }
        found = runCatching { context.graph.backup.client(context.graph.settings.current()).list() }.getOrNull()
            ?.sets?.mapNotNull { s -> s.snapshots.firstOrNull()?.let { s to it } }
            ?.filter { it.second.recordings > 0 }
            ?.maxByOrNull { it.second.createdAt }
        checked = true
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(restore::fromFile) }

    Text("이전 기록 가져오기", style = MaterialTheme.typography.titleMedium)
    Text("다른 기기나 재설치 전에 만든 백업이 있으면 지금 복원할 수 있어요. 복원한 녹음은 자동으로 전사·요약하지 않습니다.")
    found?.let { (set, snap) ->
        GtCard {
            Text("이전 기록 ${snap.recordings}개를 찾았어요", style = MaterialTheme.typography.titleSmall)
            Text("${set.deviceName.ifBlank { "기기" }} · ${snap.createdAt.replace('T', ' ').removeSuffix("Z").take(16)}", style = Gt.type.caption)
            GtButton("PC에서 복원", { restore.fromPc(set.deviceId, snap.id) }, Modifier.fillMaxWidth())
        }
    }
    if (checked && pc && found == null) Text("PC에 이 앱의 백업이 없습니다.", style = Gt.type.caption)
    if (settings.gdriveConnected) {
        GtButton("Google Drive에서 복원", {
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { DriveClient(context.graph.http, context.graph.driveAuth).list(DriveBackup.ARCHIVE_Q) } }
                    .onSuccess { driveArchives = it }
                    .onFailure { driveArchives = emptyList() }
            }
        }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
        driveArchives?.let { list ->
            DriveArchiveListSheet(list, settings.backupDeviceId, onPick = { restore.fromDriveArchive(it) }, onDismiss = { driveArchives = null })
        }
    }
    GtButton("백업 파일에서 복원", { open.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
    GtButton(if (found != null) "나중에" else "시작하기", onFinish, Modifier.fillMaxWidth(), variant = if (found != null) ButtonVariant.Ghost else ButtonVariant.Primary)
    Text("API 키와 PC 연결은 보안을 위해 백업되지 않습니다", style = Gt.type.caption)
}

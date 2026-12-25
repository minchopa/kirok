package io.github.stopthinkingman.kirok.ui

import io.github.stopthinkingman.kirok.data.update.UpdateHashException
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.stopthinkingman.kirok.data.update.*
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.GtBanner
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.Tone
import kotlinx.coroutines.*
import java.io.File

class Updates(app: Application) : AndroidViewModel(app) {
    private val settings = app.graph.settings
    private val prefs = app.getSharedPreferences("updates", 0)
    var release by mutableStateOf<Release?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    var ready by mutableStateOf<File?>(null)
    var awaitingPermission by mutableStateOf(false)

    private fun notifyUser(message: String) =
        Toast.makeText(getApplication(), message, Toast.LENGTH_SHORT).show()

    fun checkLatest(manual: Boolean) {
        if (checking || progress != null || ready != null) return
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong("last", 0) in 0L until 86_400_000L) return
        prefs.edit().putLong("last", now).apply()
        checking = true
        viewModelScope.launch {
            try {
                val latest = withContext(Dispatchers.IO) { UpdateChecker().latest(bridge = settings.current()) }
                release = latest?.takeIf { manual || it.version != prefs.getString("hidden", null) }
                if (manual && latest == null) notifyUser("현재 최신 버전입니다.")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (manual) notifyUser("업데이트를 확인할 수 없습니다.")
            } finally {
                checking = false
            }
        }
    }

    fun dismiss() {
        prefs.edit().putString("hidden", release?.version).apply()
        release = null
    }

    fun download() {
        val target = release ?: return
        if (progress != null || checking || ready != null) return
        progress = "0%"
        viewModelScope.launch {
            try {
                ready = withContext(Dispatchers.IO) {
                    UpdateDownloader(bridge = if (target.viaBridge) settings.current() else null).download(getApplication<Application>().cacheDir, target) {
                        ensureActive()
                        progress = it
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReporter.report(ReportDomain.UPDATE, if (e is UpdateHashException) ReportCode.HASH_MISMATCH else ReportCode.DOWNLOAD_FAILED, throwable = e)
                notifyUser("다운로드 또는 무결성 확인에 실패했습니다.")
            } finally {
                progress = null
            }
        }
    }
}

@Composable
private fun updates(): Updates = viewModel(LocalContext.current as ComponentActivity)

@Composable
fun StartUpdates() {
    val model = updates()
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            model.ready = null
            Toast.makeText(context, "설치 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
        }
        model.awaitingPermission = false
    }
    LaunchedEffect(model) { model.checkLatest(manual = false) }
    LaunchedEffect(model.ready, model.awaitingPermission) {
        val apk = model.ready ?: return@LaunchedEffect
        if (model.awaitingPermission) return@LaunchedEffect
        try {
            if (!context.packageManager.canRequestPackageInstalls()) {
                model.awaitingPermission = true
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            } else {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
                context.startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                model.ready = null
            }
        } catch (e: RuntimeException) {
            ErrorReporter.report(ReportDomain.UPDATE, ReportCode.INSTALL_FAILED, throwable = e)
            model.ready = null
            model.awaitingPermission = false
            Toast.makeText(context, "설치 화면을 열 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
fun UpdateBanner() {
    val model = updates()
    val version = model.release?.version ?: return
    val idle = model.progress == null && !model.checking && model.ready == null
    Column {
        GtBanner("새 버전 v$version 출시", body = model.progress, tone = Tone.INFO,
            actionText = if (idle) "업데이트" else null, onAction = model::download)
        if (idle) TextButton(onClick = model::dismiss) { Text("닫기") }
    }
}

@Composable
fun UpdateSettings() {
    val model = updates()
    GtListRow(if (model.checking) "확인 중…" else "업데이트 확인",
        enabled = !model.checking && model.progress == null && model.ready == null,
        onClick = { model.checkLatest(manual = true) })
    UpdateBanner()
}

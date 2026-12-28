package io.github.stopthinkingman.kirok.ui.settings

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.KirokApp
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.library.LibraryRunner
import io.github.stopthinkingman.kirok.data.library.WebTrash
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.LibraryClient
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.onboarding.openUrl
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.Gt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Said wherever a bridge before 0.9.0 is connected. */
internal const val BRIDGE_TOO_OLD = "PC 브리지를 0.9.0 이상으로 업데이트해 주세요"

/** "PC 웹 뷰어" below the PC bridge. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WebViewerGroup(settings: AppSettings, messages: SnackbarHostState) {
    val context = LocalContext.current
    val g = context.graph
    val app = context.applicationContext as KirokApp
    val scope = rememberCoroutineScope()
    fun say(text: String) { scope.launch { messages.showSnackbar(text) } }
    val status by g.library.status.collectAsState()
    var asking by rememberSaveable { mutableStateOf(false) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    var code by remember { mutableStateOf<LibraryClient.LoginCode?>(null) }
    var busy by remember { mutableStateOf(false) }
    val there = settings.bridgeConfigured && settings.bridgeCapabilities.library
    val on = settings.webLibraryEnabled && there

    if (asking) GtConfirmDialog("PC 웹 뷰어를 켤까요?", "요약과 전사문이 PC에 저장됩니다. 음성은 보내지 않습니다.", "켜기", {
        asking = false
        app.appScope.launch { g.settings.setWebLibrary(true); g.library.sync() }
    }, { asking = false }, icon = GtIcons.computer, destructive = false)
    if (leaving) GtBottomSheet({ leaving = false }, "PC 웹 뷰어 끄기") {
        fun off(delete: Boolean) {
            leaving = false
            app.appScope.launch {
                val r = runCatching { g.library.turnOff(delete) }
                say(r.exceptionOrNull()?.let { "PC 사본을 지우지 못해 끄지 않았습니다" } ?: if (delete) "끄고 PC 사본을 지웠습니다" else "PC 웹 뷰어를 껐습니다")
            }
        }
        GtListRow("끄고 PC 사본 지우기", titleColor = Gt.colors.error, onClick = { off(true) })
        GtListRow("끄기만", subtitle = "PC 사본은 남습니다", onClick = { off(false) })
    }
    code?.let { c ->
        GtBottomSheet({ code = null }, "로그인 코드") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SelectionContainer { Text(c.code, style = Gt.type.h1) }
                SelectionContainer { Text(c.url.substringBefore('#'), style = Gt.type.body) }
                Text("5분 안에 한 번 쓸 수 있습니다", style = Gt.type.caption)
            }
        }
    }
    fun login(use: (LibraryClient.LoginCode) -> Unit) {
        busy = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { g.library.loginCode() } }.onSuccess(use).onFailure { say(LibraryRunner.message(it)) }
            busy = false
        }
    }
    SettingsGroup(header = "PC 웹 뷰어") {
        SettingsSwitchRow("PC 웹 뷰어", on, { if (it) asking = true else leaving = true }, enabled = there, subtitle = when {
            !settings.bridgeConfigured -> "PC 브리지를 먼저 연결해 주세요"
            !there -> BRIDGE_TOO_OLD
            else -> "PC 브라우저에서 기록을 보고 고칩니다"
        })
        if (on) {
            SettingsRow("브라우저로 열기", enabled = !busy, chevron = true, onClick = { login { openUrl(context, it.phoneUrl(settings.bridgeUrl)) } })
            SettingsRow("로그인 코드 보기", enabled = !busy, chevron = true, onClick = { login { code = it } })
            SettingsRow("지금 동기화", enabled = !status.running, onClick = {
                app.appScope.launch {
                    when (g.library.sync()) {
                        LibraryRunner.Outcome.HELD -> say("Wi‑Fi에 연결되면 동기화합니다")
                        LibraryRunner.Outcome.DONE -> say("동기화했습니다")
                        else -> Unit // the row says it
                    }
                }
            }, subtitle = when {
                status.running -> "동기화하는 중"
                status.error != null -> status.error
                settings.webLibraryLastSyncMs == 0L -> "아직 동기화하지 않았습니다"
                else -> "마지막 동기화 " + DateUtils.getRelativeTimeSpanString(settings.webLibraryLastSyncMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            })
        }
    }
}

/** Recordings deleted on the web, for as long as they can come back. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WebDeletedRow() {
    val g = LocalContext.current.graph
    val app = LocalContext.current.applicationContext as KirokApp
    var rows by remember { mutableStateOf<List<Pair<RecordingEntity, Int>>>(emptyList()) }
    var open by rememberSaveable { mutableStateOf(false) }
    var picked by remember { mutableStateOf<RecordingEntity?>(null) }
    var wipe by remember { mutableStateOf<RecordingEntity?>(null) }
    val count by g.recordings.observeTombstoneCount().collectAsState(initial = 0)
    var turn by remember { mutableStateOf(0) }
    LaunchedEffect(count, turn) {
        rows = withContext(Dispatchers.IO) {
            runCatching {
                g.readable.trash.marks().entries.sortedByDescending { it.value.sinceMs }.mapNotNull { (id, m) -> g.recordings.get(id)?.let { it to WebTrash.daysLeft(m, System.currentTimeMillis()) } }
            }.getOrDefault(emptyList())
        }
    }
    if (rows.isEmpty()) return
    SettingsRow("웹에서 지운 녹음", value = "${rows.size}개", chevron = true, onClick = { open = true })
    if (open) GtBottomSheet({ open = false }, "웹에서 지운 녹음") {
        rows.forEach { (r, days) -> GtListRow(r.title ?: r.displayName, subtitle = "웹에서 지움 · ${days}일 뒤 완전히 삭제", chevron = true, onClick = { picked = r }) }
    }
    picked?.let { r ->
        GtBottomSheet({ picked = null }, r.title ?: r.displayName) {
            GtListRow("되돌리기", onClick = { picked = null; app.appScope.launch { g.deletes.restore(listOf(r.id)); turn++ } })
            GtListRow("바로 지우기", titleColor = Gt.colors.error, onClick = { picked = null; wipe = r })
        }
    }
    wipe?.let { r ->
        GtConfirmDialog("완전히 지울까요?", "전사문과 요약, 메모를 되돌릴 수 없습니다. 음성 파일은 그대로입니다.", "지우기", {
            wipe = null
            app.appScope.launch { g.deletes.purgeNow(listOf(r.id)); turn++ }
        }, { wipe = null }, destructive = true)
    }
}

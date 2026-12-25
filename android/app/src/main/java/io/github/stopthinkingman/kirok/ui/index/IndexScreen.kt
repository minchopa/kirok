@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package io.github.stopthinkingman.kirok.ui.index

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.data.index.AudioIndex
import io.github.stopthinkingman.kirok.data.index.AudioKind
import io.github.stopthinkingman.kirok.data.index.Existing
import io.github.stopthinkingman.kirok.data.index.IndexFilter
import io.github.stopthinkingman.kirok.data.index.IndexKind
import io.github.stopthinkingman.kirok.data.index.IndexPeriod
import io.github.stopthinkingman.kirok.data.index.IndexedAudio
import io.github.stopthinkingman.kirok.ui.common.Format
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.share.IndexImportConfirmSheet
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import java.time.LocalDate

/** v3.1 §2: 기기 음성 파일 색인 — filter, list, selection, preparation, then the I6 sheet. */
@Composable
fun IndexScreen(back: () -> Unit, openRecording: (Long) -> Unit, vm: IndexViewModel = viewModel()) {
    val context = LocalContext.current
    val permission = Manifest.permission.READ_MEDIA_AUDIO
    var allowed by remember { mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) }
    var asked by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(RequestPermission()) { allowed = it; asked = true }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.events.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(allowed) { if (allowed) vm.load() }

    val prefs by vm.settings.collectAsState()
    val stt = prefs ?: io.github.stopthinkingman.kirok.data.prefs.AppSettings()
    val items by vm.items.collectAsState()
    val loading by vm.loading.collectAsState()
    val truncated by vm.truncated.collectAsState()
    val filter by vm.filter.collectAsState()
    val visible by vm.visible.collectAsState()
    val selected by vm.selected.collectAsState()
    val progress by vm.progress.collectAsState()
    val staged by vm.staged.collectAsState()
    var filterSheet by remember { mutableStateOf(false) }
    var otherOpen by remember { mutableStateOf(false) }

    GtScaffold("기기 녹음 찾아보기", large = false, navigationIcon = { GtBackButton(back) }, actions = {
        GtIconButton(GtIcons.tune, "조건", { filterSheet = true })
    }, bottomBar = {
        if (allowed) Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            progress?.let { (d, t) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LinearProgressIndicator({ if (t == 0) 0f else d / t.toFloat() }, Modifier.weight(1f))
                    Text("  $d/$t  ")
                    TextButton(vm::cancelPrepare) { Text("취소") }
                }
            }
            val chosen = items.orEmpty().filter { it.uri in selected }
            val t = AudioIndex.totals(chosen, stt.sttBudget)
            Text("선택 ${t.count}개 · 예상 전사 비용 ${stt.costLabel(t.costMicros)}", style = MaterialTheme.typography.bodyMedium)
            if (t.count > AudioIndex.MAX_SELECT) Text(AudioIndex.MAX_SELECT_MESSAGE, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            val can = AudioIndex.canTake(t.count) && progress == null
            // Below each other where half the width breaks the words of the labels.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val add: @Composable (Modifier) -> Unit = { GtButton("목록에만 담기", vm::listOnly, it, variant = ButtonVariant.Secondary, enabled = can) }
                val start: @Composable (Modifier) -> Unit = { GtButton("예상 비용 확인 후 전사 시작", vm::prepareStart, it, enabled = can) }
                if (maxWidth < 300.dp) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { add(Modifier.fillMaxWidth()); start(Modifier.fillMaxWidth()) }
                else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { add(Modifier.weight(1f)); start(Modifier.weight(1.4f)) }
            }
        }
    }) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (!allowed) {
                val activity = context as? android.app.Activity
                val blocked = asked && activity?.shouldShowRequestPermissionRationale(permission) == false
                GtEmptyState(
                    GtIcons.folder, "오디오 접근 권한이 필요합니다",
                    body = "기기의 녹음 파일 이름·길이만 읽어 목록을 보여 줍니다. 조회만으로는 아무것도 전송하지 않습니다.",
                    actionText = if (blocked) "앱 설정 열기" else "허용",
                    onAction = {
                        if (blocked) context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                        else request.launch(permission)
                    },
                )
            } else PullToRefreshBox(loading, { vm.load() }) {
                val (main, other) = visible
                LazyColumn(Modifier.fillMaxSize().gtContentWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                    item(key = "keyword") {
                        OutlinedTextField(filter.keyword, { vm.filter.value = filter.copy(keyword = it) }, Modifier.fillMaxWidth(),
                            placeholder = { Text("파일명 키워드 (공백으로 여러 단어)") }, singleLine = true)
                    }
                    item(key = "chips") { FilterChips(filter, { filterSheet = true }) { vm.setFilter(it) } }
                    item(key = "summary") {
                        val t = AudioIndex.totals(main, stt.sttBudget)
                        val found = "조건에 맞는 파일 ${t.count}개 · 총 ${Format.totalDuration(t.totalMs)}"
                        // Beside the two buttons a narrow window or a large font would leave the text one letter wide.
                        GtFit(300.dp) { tight ->
                            Column {
                                if (tight) Text(found, style = MaterialTheme.typography.bodyMedium)
                                FlowRow(verticalArrangement = Arrangement.Center) {
                                    if (!tight) Text(found, Modifier.weight(1f).align(Alignment.CenterVertically), style = MaterialTheme.typography.bodyMedium)
                                    TextButton(vm::selectAll) { Text("전체 선택") }
                                    TextButton(vm::clearSelection) { Text("선택 해제") }
                                }
                            }
                        }
                        if (truncated) Text("최근 ${AudioIndex.QUERY_LIMIT}개만 표시", style = MaterialTheme.typography.bodySmall)
                    }
                    if (items != null && main.isEmpty() && other.isEmpty()) item(key = "empty") {
                        GtEmptyState(GtIcons.mic, if (items.orEmpty().isEmpty()) "기기에서 녹음을 찾지 못했어요" else "조건에 맞는 파일이 없어요",
                            body = "조건을 바꾸거나 당겨서 새로 고침하세요.")
                    }
                    items(main, key = { it.uri }) { a -> Row_(a, a.uri in selected, { vm.toggle(a) }, openRecording) }
                    if (other.isNotEmpty()) {
                        item(key = "other") {
                            GtSectionHeader("기타 오디오", count = other.size, trailing = {
                                TextButton({ otherOpen = !otherOpen }) { Text(if (otherOpen) "접기" else "펼치기") }
                            })
                        }
                        if (otherOpen) items(other, key = { "o-" + it.uri }) { a -> Row_(a, a.uri in selected, { vm.toggle(a) }, openRecording) }
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
    if (filterSheet) FilterSheet(filter, items.orEmpty(), { filterSheet = false }) { vm.setFilter(it) }
    staged?.let { st ->
        val c = vm.confirm()
        val revive by vm.revive.collectAsState()
        val bulkAck by vm.bulkAck.collectAsState()
        val route by vm.routeNow.collectAsState()
        val settings by vm.settings.collectAsState()
        if (c != null) IndexImportConfirmSheet(
            batch = st.batch, confirm = c, revive = revive, onToggleRevive = vm::toggleRevive,
            bulkAck = bulkAck, onBulkAck = { vm.bulkAck.value = it },
            wifiWaiting = WifiWait.showsWaiting(settings?.wifiOnly == true, route),
            onStart = { vm.start(it) }, onListOnly = vm::listOnlyFromSheet, onCancel = vm::dismissSheet,
        )
    }
}

@Composable
private fun Row_(a: IndexedAudio, checked: Boolean, toggle: () -> Unit, open: (Long) -> Unit) {
    val live = a.existing == Existing.LIVE
    GtListRow(
        a.displayName,
        subtitle = listOfNotNull(
            Format.date(a.displayTimeMs),
            if (a.durationKnown) Format.duration(a.durationMs) else "길이 확인 필요",
            a.relativePath?.trimEnd('/'),
            when (a.kind) { AudioKind.CALL -> "통화"; AudioKind.VOICE -> "음성"; AudioKind.OTHER -> "기타" },
            when (a.existing) { Existing.LIVE -> "이미 있는 녹음"; Existing.DELETED -> "삭제했던 녹음"; null -> null },
        ).joinToString(" · "),
        onClick = if (live) a.existingId?.let { id -> { open(id) } } else toggle,
        chevron = live,
        trailing = if (live) null else ({ Checkbox(checked, { toggle() }, Modifier.namedByRow()) }),
    )
}

@Composable
private fun FilterChips(f: IndexFilter, more: () -> Unit, set: (IndexFilter) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
        item { GtChip(if (f.period == IndexPeriod.SINCE) "${f.sinceDate ?: "날짜"} 이후" else f.period.labelKo, true, more, trailingIcon = GtIcons.expandMore) }
        item { GtChip("${f.minSec}초 이상" + (f.maxMin?.let { " · ${it}분 이하" } ?: ""), true, more, trailingIcon = GtIcons.expandMore) }
        IndexKind.entries.forEach { k -> item { GtChip(k.labelKo, f.kind == k, { set(f.copy(kind = k)) }) } }
        item { GtChip(if (f.folders.isEmpty()) "모든 폴더" else "폴더 ${f.folders.size}개", f.folders.isNotEmpty(), more, leadingIcon = GtIcons.folder) }
    }
}

@Composable
private fun FilterSheet(f: IndexFilter, items: List<IndexedAudio>, close: () -> Unit, set: (IndexFilter) -> Unit) {
    GtBottomSheet(close, "조건") {
        Text("기간", style = MaterialTheme.typography.labelLarge)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(IndexPeriod.entries) { p -> GtChip(p.labelKo, f.period == p, {
                set(f.copy(period = p, sinceDate = if (p == IndexPeriod.SINCE) f.sinceDate ?: LocalDate.now().minusDays(30) else f.sinceDate))
            }) }
        }
        if (f.period == IndexPeriod.SINCE) {
            var text by remember(f.sinceDate) { mutableStateOf(f.sinceDate?.toString().orEmpty()) }
            val date = runCatching { LocalDate.parse(text) }.getOrNull()
            OutlinedTextField(text, { text = it; runCatching { LocalDate.parse(it) }.getOrNull()?.let { d -> set(f.copy(sinceDate = d)) } },
                label = { Text("기준 날짜 (YYYY-MM-DD, 그날 00:00부터)") }, isError = date == null, singleLine = true)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var min by remember(f.minSec) { mutableStateOf(f.minSec.toString()) }
            var max by remember(f.maxMin) { mutableStateOf(f.maxMin?.toString().orEmpty()) }
            OutlinedTextField(min, { min = it; it.toIntOrNull()?.takeIf { v -> v in 0..3600 }?.let { v -> set(f.copy(minSec = v)) } },
                Modifier.weight(1f), label = { Text("최소 길이(초)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(max, { max = it; set(f.copy(maxMin = it.toIntOrNull()?.takeIf { v -> v > 0 })) },
                Modifier.weight(1f), label = { Text("최대 길이(분, 비우면 제한 없음)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
        GtListRow("기타 오디오 포함", subtitle = "벨소리·음악 폴더 등 · 전체 선택에는 포함되지 않습니다") { GtSwitch(f.includeOther, { set(f.copy(includeOther = it)) }) }
        GtListRow("이미 목록에 있는 파일 숨기기") { GtSwitch(f.hideExisting, { set(f.copy(hideExisting = it)) }) }
        Text("폴더", style = MaterialTheme.typography.labelLarge)
        GtListRow("모든 폴더", onClick = { set(f.copy(folders = emptySet())) }, trailing = { if (f.folders.isEmpty()) Text("✓") })
        f.folderCounts(items).forEach { (folder, n) ->
            val on = folder in f.folders
            GtListRow(folder.ifEmpty { "(경로 없음)" }, value = "${n}개", onClick = { set(f.copy(folders = if (on) f.folders - folder else f.folders + folder)) },
                trailing = { Checkbox(on, { set(f.copy(folders = if (on) f.folders - folder else f.folders + folder)) }, Modifier.namedByRow()) })
        }
        GtButton("닫기", close, Modifier.fillMaxWidth(), variant = ButtonVariant.Ghost)
    }
}

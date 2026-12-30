@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.home

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.stopthinkingman.kirok.voice.VoiceMessages
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.db.RecordingListItem
import io.github.stopthinkingman.kirok.data.export.ExportFiles
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.search.HitField
import io.github.stopthinkingman.kirok.data.search.SearchField
import io.github.stopthinkingman.kirok.data.search.SearchHit
import io.github.stopthinkingman.kirok.data.search.SearchHits
import io.github.stopthinkingman.kirok.data.search.SearchQuery
import io.github.stopthinkingman.kirok.ui.common.Format
import io.github.stopthinkingman.kirok.ui.common.StateBadge
import io.github.stopthinkingman.kirok.ui.components.ButtonSize
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBadge
import io.github.stopthinkingman.kirok.ui.components.GtBanner
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtCard
import io.github.stopthinkingman.kirok.ui.components.GtChip
import io.github.stopthinkingman.kirok.ui.components.GtConfirmDialog
import io.github.stopthinkingman.kirok.ui.components.GtEmptyState
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.components.GtIconButton
import io.github.stopthinkingman.kirok.ui.components.GtListGroup
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtScaffold
import io.github.stopthinkingman.kirok.ui.components.GtSearchField
import io.github.stopthinkingman.kirok.ui.components.GtSectionHeader
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.theme.tnum
import io.github.stopthinkingman.kirok.worker.PeriodicScanWorker
import kotlinx.coroutines.launch

private data class DeleteRequest(val ids: List<Long>, val label: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    settings: AppSettings,
    openDetail: (Long) -> Unit,
    openSettings: () -> Unit,
    modifier: Modifier = Modifier,
    selectedId: Long? = null,
    narrow: Boolean = false,
    /** Space after the cards beside a recording; null: the same as before them. */
    cardsEnd: Dp? = null,
    openRecorder: (() -> Unit)? = null,
    openFolders: (() -> Unit)? = null,
    openAsk: ((List<Long>) -> Unit)? = null,
    openIndex: (() -> Unit)? = null,
    openSearchResult: ((Long, Long?, String) -> Unit)? = null,
    /** The start guide and the offer to look for recordings: only in the home itself, not in the list beside a recording. */
    homeCards: Boolean = true,
    vm: HomeViewModel = viewModel(),
) {
    val c = Gt.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lists by vm.lists.collectAsState()
    val query by vm.query.collectAsState()
    val searchField by vm.searchField.collectAsState()
    val hits by vm.hits.collectAsState()
    val filter by vm.filter.collectAsState()
    val spent by vm.spentMicros.collectAsState()
    val bridge by vm.bridge.collectAsState()
    val refreshing by vm.refreshing.collectAsState()
    val selection by vm.selection.collectAsState()
    val tags by vm.tags.collectAsState()
    val collectionFilter by vm.collection.collectAsState()
    val collections by vm.collections.collectAsState()
    val sort by vm.sort.collectAsState()
    var collectionSheet by remember { mutableStateOf(false) }
    var moveSheet by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    // §6.11: several files at once, then the I6 confirmation sheet (length · cost · template).
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) vm.stagePicked(uris) }
    val pendingImport by vm.pendingImport.collectAsState()
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var statusSheet by remember { mutableStateOf(false) }
    val bulkHeld by vm.bulkHeld.collectAsState()
    val wifiWaitCount by vm.wifiWaitCount.collectAsState()
    val wifiWaiting by vm.wifiWaiting.collectAsState()
    var bulkSheet by remember { mutableStateOf(false) }
    val graph = androidx.compose.ui.platform.LocalContext.current.graph
    val voiceProfiles by remember { graph.voiceStore.observeProfiles() }.collectAsState(initial = emptyList())
    var voiceConsent by rememberSaveable { mutableStateOf(false) }
    if (voiceConsent) io.github.stopthinkingman.kirok.ui.voice.VoiceConsentSheet { voiceConsent = false }
    var skippedOpen by rememberSaveable { mutableStateOf(false) }
    var deleteRequest by remember { mutableStateOf<DeleteRequest?>(null) }
    val selecting = selection.isNotEmpty()
    val searchFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) { vm.onAppOpened() }
    // v3.1 §2.2: automatic metadata-only index once, when the permission is there.
    LaunchedEffect(openIndex) {
        if (openIndex != null && homeCards) vm.maybeOfferIndex(context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }
    val indexOffer by vm.indexOffer.collectAsState()
    var transcribeSheet by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        vm.events.collect { e -> if (e is HomeEvent.Message) launch { snackbar.showSnackbar(e.text) } }
    }
    BackHandler(enabled = selecting) { vm.clearSelection() }
    BackHandler(enabled = !selecting && searchOpen) { searchOpen = false; vm.query.value = "" }

    fun requestDelete(rows: List<RecordingListItem>) {
        if (rows.isEmpty()) return
        val label = if (rows.size == 1) "'${rows[0].title ?: rows[0].displayName}'" else "녹음 ${rows.size}개"
        deleteRequest = DeleteRequest(rows.map { it.id }, label)
    }

    GtScaffold(
        title = "녹음",
        modifier = modifier,
        large = !narrow,
        snackbarHostState = snackbar,
        topBar = if (selecting) ({
            SelectionBar(selection.size, onClose = vm::clearSelection, onSelectAll = vm::selectAll, onMove = { moveSheet = true },
                onTranscribe = if (vm.processable(selection).isNotEmpty()) ({ transcribeSheet = true }) else null)
        }) else null,
        actions = {
            GtIconButton(GtIcons.search, "검색", { searchOpen = !searchOpen; if (!searchOpen) vm.query.value = "" })
            if (openAsk != null) GtIconButton(GtIcons.autoAwesome, "전체 녹음에 질문", { openAsk(emptyList()) })
            Box {
                var sortMenu by remember { mutableStateOf(false) }
                GtIconButton(GtIcons.tune, "정렬", { sortMenu = true })
                DropdownMenu(sortMenu, { sortMenu = false }) {
                    io.github.stopthinkingman.kirok.data.organize.RecordingSort.entries.forEach { s ->
                        DropdownMenuItem({ Text((if (s == sort) "✓ " else "") + s.labelKo) }, { sortMenu = false; vm.setSort(s) })
                    }
                }
            }
            GtIconButton(GtIcons.settings, "설정", openSettings)
        },
        floatingActionButton = {
            // §2: (+) → 녹음 시작 · 파일 올리기 · 폴더 등록
            if (!selecting) Box {
                var addMenu by remember { mutableStateOf(false) }
                FloatingActionButton(
                    onClick = { if (openRecorder == null && openFolders == null) importer.launch(arrayOf("audio/*")) else addMenu = true },
                    containerColor = c.accent, contentColor = c.onAccent, shape = GtShapes.full,
                ) { GtIcon(GtIcons.add, "추가", tint = c.onAccent) }
                DropdownMenu(addMenu, { addMenu = false }) {
                    if (openRecorder != null && settings.showRecordButton) DropdownMenuItem({ Text("녹음 시작") }, { addMenu = false; openRecorder() })
                    DropdownMenuItem({ Text("파일 올리기") }, { addMenu = false; importer.launch(arrayOf("audio/*")) })
                    if (openFolders != null) DropdownMenuItem({ Text("폴더 등록") }, { addMenu = false; openFolders() })
                    if (openIndex != null) DropdownMenuItem({ Text("기기 녹음 찾아보기") }, { addMenu = false; openIndex() })
                }
            }
        },
        bottomBar = {
            if (selecting) SelectionActions(
                onStar = { vm.toggleStar(selection) },
                onShare = {
                    val ids = selection.toList()
                    scope.launch {
                        try {
                            val text = vm.shareText(ids)
                            if (text.isBlank()) {
                                snackbar.showSnackbar("공유할 내용이 없습니다")
                                return@launch
                            }
                            val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                ExportFiles.writeUnique(
                                    context,
                                    io.github.stopthinkingman.kirok.data.export.ExportFormatter.fileName("녹음 ${ids.size}개", "md"),
                                    text.toByteArray(),
                                )
                            }
                            val ok = ExportFiles.shareFile(context, file, "text/markdown", "녹음 ${ids.size}개")
                            if (!ok) snackbar.showSnackbar("공유할 수 있는 앱이 없습니다")
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            snackbar.showSnackbar("공유 파일을 만들지 못했습니다")
                        }
                    }
                },
                onDelete = { requestDelete(lists.all.filter { it.id in selection }) },
                onAsk = openAsk?.let { f -> { f(selection.toList()); vm.clearSelection() } },
                onDeliver = if (settings.bridgeConfigured) ({ vm.deliverSinks(selection) }) else null,
            )
        },
    ) { padding ->
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = { vm.refresh() }, modifier = Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                Modifier.fillMaxSize().gtContentWidth(),
                contentPadding = PaddingValues(start = gutter(narrow), end = cardsEnd ?: gutter(narrow), bottom = 96.dp),
            ) {
                if (io.github.stopthinkingman.kirok.BuildConfig.ENABLE_SELF_UPDATE) item(key = "updates") {
                    io.github.stopthinkingman.kirok.ui.UpdateBanner()
                }
                item(key = "status") {
                    StatusLine(bridge) { statusSheet = true }
                }
                if (openRecorder != null && homeCards) item(key = "checklist") {
                    StartChecklistCard(
                        settings, hasTranscribedRecording = lists.all.any { it.state.hasTranscript },
                        openRecorder = openRecorder,
                    )
                }
                if (searchOpen) item(key = "search") {
                    LaunchedEffect(Unit) { runCatching { searchFocus.requestFocus() } }
                    GtSearchField(query, { vm.query.value = it }, "전사문·요약·메모 검색", Modifier.padding(top = GtSpace.sm), searchFocus)
                }
                if (query.isNotBlank()) item(key = "search-fields") {
                    LazyRow(Modifier.fillMaxWidth().padding(vertical = GtSpace.xs), horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
                        SearchField.entries.forEach { f ->
                            item(key = f.name) {
                                GtChip(f.labelKo, searchField == f, { vm.searchField.value = f })
                            }
                        }
                    }
                }
                item(key = "filters") {
                    val label = when (val c = collectionFilter) {
                        io.github.stopthinkingman.kirok.data.organize.CollectionFilter.All -> "컬렉션"
                        io.github.stopthinkingman.kirok.data.organize.CollectionFilter.Unfiled -> "미분류"
                        is io.github.stopthinkingman.kirok.data.organize.CollectionFilter.Of -> collections.firstOrNull { it.id == c.id }?.name ?: "컬렉션"
                    }
                    FilterRow(filter, tags, label, collectionFilter != io.github.stopthinkingman.kirok.data.organize.CollectionFilter.All, { collectionSheet = true }) { vm.filter.value = it }
                }
                if (bulkHeld.isNotEmpty()) item(key = "bulk") {
                    val totalMs = bulkHeld.sumOf { it.durationMs }
                    val cost = bulkHeld.sumOf { settings.sttBudget.estimateMicros(it.durationMs) }
                    GtBanner(
                        "새 녹음 ${bulkHeld.size}개(총 ${io.github.stopthinkingman.kirok.ui.common.Format.totalDuration(totalMs)}, 예상 ${settings.costLabel(cost)})가 한꺼번에 감지됐습니다",
                        "확인하기 전에는 처리하지 않습니다.",
                        tone = Tone.WARNING, actionText = "확인", onAction = { bulkSheet = true }, modifier = Modifier.padding(top = GtSpace.md),
                    )
                }
                indexOffer?.let { (calls, voice) ->
                    item(key = "index-offer") {
                        GtBanner(
                            "기기에서 녹음 ${calls + voice}개를 찾았습니다(통화 $calls · 음성 $voice)",
                            "아직 처리하지 않았습니다.",
                            tone = Tone.INFO, icon = GtIcons.search, actionText = "살펴보기",
                            onAction = { vm.dismissIndexOffer(); openIndex?.invoke() }, modifier = Modifier.padding(top = GtSpace.md),
                        )
                        androidx.compose.material3.TextButton({ vm.dismissIndexOffer() }) { Text("닫기") }
                    }
                }
                if (VoiceMessages.offerRestored(settings, voiceProfiles.size)) item(key = "voice-restored") {
                    GtBanner(
                        "복원된 음성 지문 ${voiceProfiles.size}명 · 이 기기에서 켜기",
                        "켜면 다음 녹음부터 이름을 표시합니다.",
                        tone = Tone.INFO, icon = GtIcons.recordVoiceOver, actionText = "켜기",
                        onAction = { voiceConsent = true }, modifier = Modifier.padding(top = GtSpace.md),
                    )
                    androidx.compose.material3.TextButton({ scope.launch { graph.settings.closeVoiceRestored() } }) { Text("닫기") }
                }
                if (wifiWaitCount > 0) item(key = "wifi-wait") {
                    GtBanner(
                        "${io.github.stopthinkingman.kirok.data.budget.WifiWait.LABEL} ${wifiWaitCount}개",
                        "Wi‑Fi에 연결되면 이어서 처리합니다.",
                        tone = Tone.INFO, actionText = "설정", onAction = openSettings, modifier = Modifier.padding(top = GtSpace.md),
                    )
                }
                banner(settings)?.let { (title, body, action) ->
                    item(key = "banner") {
                        GtBanner(title, body, tone = Tone.WARNING, actionText = action, onAction = openSettings, modifier = Modifier.padding(top = GtSpace.md))
                    }
                }
                val cardArgs = CardArgs(
                    selection, selectedId, vm, ::requestDelete, openDetail, wifiWaiting, narrow,
                    query = query.trim(), searching = query.isNotBlank(), hits = hits,
                    openResult = { id, tMs, q -> openSearchResult?.invoke(id, tMs, q) ?: openDetail(id) },
                )
                if (lists.pinned.isNotEmpty()) {
                    item(key = "h-pinned") { GtSectionHeader("고정됨", count = lists.pinned.size) }
                    cards(lists.pinned, cardArgs)
                }
                if (lists.active.isNotEmpty()) {
                    item(key = "h-active") { GtSectionHeader("조치 필요 · 처리 중", count = lists.active.size) }
                    cards(lists.active, cardArgs)
                }
                lists.groups.forEach { g ->
                    item(key = "h-${g.label}") { GtSectionHeader(g.label) }
                    cards(g.items, cardArgs)
                }
                if (lists.skipped.isNotEmpty()) {
                    item(key = "h-skipped") {
                        GtSectionHeader("미처리", count = lists.skipped.size) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (skippedOpen) GtButton("모두 숨기기", { requestDelete(lists.skipped) }, variant = ButtonVariant.Ghost, size = ButtonSize.Sm)
                                GtIconButton(if (skippedOpen) GtIcons.expandLess else GtIcons.expandMore, if (skippedOpen) "접기" else "펼치기", { skippedOpen = !skippedOpen })
                            }
                        }
                    }
                    if (skippedOpen) cards(lists.skipped, cardArgs, processable = true)
                }
                if (lists.isEmpty) item(key = "empty") {
                    if (query.isNotBlank() || filter != HomeFilter.All) {
                        GtEmptyState(GtIcons.search, "결과가 없습니다", "다른 검색어나 필터를 써 보세요.")
                    } else {
                        GtEmptyState(
                            GtIcons.mic, "아직 녹음이 없습니다",
                            "녹음하거나 통화를 마치면 여기에 나타납니다.",
                            actionText = "파일 가져오기", onAction = { importer.launch(arrayOf("audio/*")) },
                        )
                    }
                }
            }
        }
    }

    deleteRequest?.let { req ->
        val busy = vm.inProgressCount(req.ids)
        GtConfirmDialog(
            title = "${req.label}를 목록에서 삭제할까요?",
            body = "휴지통으로 옮깁니다. 30일 동안 설정의 휴지통에서 복원할 수 있고, 그 뒤에는 전사문·요약·메모와 공유로 가져온 사본이 완전히 삭제됩니다. 기기의 원본 녹음 파일은 남습니다. 삭제한 녹음은 자동으로 다시 나타나지 않습니다." +
                if (busy > 0) "\n처리 중인 ${busy}개는 제외됩니다." else "",
            confirmText = "삭제",
            onConfirm = { vm.delete(req.ids, req.label); deleteRequest = null },
            onDismiss = { deleteRequest = null },
        )
    }
    pendingImport?.let { batch ->
        io.github.stopthinkingman.kirok.ui.share.ImportConfirmSheet(
            batch,
            onStart = { t -> vm.commitImport(true, t) },
            onListOnly = { vm.commitImport(false, io.github.stopthinkingman.kirok.data.model.RecordingType.AUTO) },
            onCancel = vm::cancelImport,
            onOpen = { id -> vm.cancelImport(); openDetail(id) },
            wifiWaiting = wifiWaiting,
        )
    }
    if (bulkSheet) GtBottomSheet({ bulkSheet = false }, "한꺼번에 감지된 새 녹음 ${bulkHeld.size}개") {
        val totalMs = bulkHeld.sumOf { it.durationMs }
        val cost = bulkHeld.sumOf { settings.sttBudget.estimateMicros(it.durationMs) }
        Text("총 ${io.github.stopthinkingman.kirok.ui.common.Format.totalDuration(totalMs)} · 예상 전사 비용 ${settings.costLabel(cost)}")
        bulkHeld.take(20).forEach { Text("· ${it.displayName}", style = MaterialTheme.typography.bodySmall) }
        if (bulkHeld.size > 20) Text("외 ${bulkHeld.size - 20}개", style = MaterialTheme.typography.bodySmall)
        GtButton("${bulkHeld.size}개 모두 처리", onClick = { vm.approveBulk(bulkHeld.map { it.id }); bulkSheet = false }, modifier = Modifier.fillMaxWidth())
        GtButton("미처리로 두기", variant = ButtonVariant.Secondary, onClick = { vm.dismissBulk(bulkHeld.map { it.id }); bulkSheet = false }, modifier = Modifier.fillMaxWidth())
    }
    if (collectionSheet) CollectionSheet(collections, collectionFilter, vm, onPick = { vm.collection.value = it; collectionSheet = false }) { collectionSheet = false }
    if (transcribeSheet) {
        val rows = vm.processable(selection)
        val totalMs = rows.sumOf { it.durationMs }
        val cost = rows.sumOf { settings.sttBudget.estimateMicros(it.durationMs) }
        val remaining = settings.monthlyBudgetMicros - spent
        val wifiWaiting by vm.wifiWaiting.collectAsState()
        GtBottomSheet({ transcribeSheet = false }, "선택한 ${rows.size}개 전사") {
            Text("총 ${io.github.stopthinkingman.kirok.ui.common.Format.totalDuration(totalMs)} · 예상 전사 비용 ${settings.costLabel(cost)}")
            Text("이번 달 남은 예산 ${io.github.stopthinkingman.kirok.data.budget.Money.format(maxOf(remaining, 0))}", style = MaterialTheme.typography.bodySmall)
            if (wifiWaiting) Text("Wi‑Fi에 연결되면 전사를 시작합니다", style = MaterialTheme.typography.bodySmall)
            val reason = when {
                settings.transcribeNotReadyReason != null -> settings.transcribeNotReadyReason
                cost > 0 && cost > remaining -> "예상 비용이 이번 달 남은 예산을 넘습니다"
                else -> null
            }
            reason?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            GtButton("전사 시작", onClick = { vm.processSelected(rows.map { it.id }); transcribeSheet = false }, enabled = reason == null && rows.isNotEmpty(), modifier = Modifier.fillMaxWidth())
            GtButton("취소", variant = ButtonVariant.Ghost, onClick = { transcribeSheet = false }, modifier = Modifier.fillMaxWidth())
        }
    }
    if (moveSheet) GtBottomSheet({ moveSheet = false }, "${selection.size}개를 컬렉션으로 이동") {
        var name by remember { mutableStateOf("") }
        GtListRow("미분류", onClick = { vm.moveTo(selection, null); moveSheet = false })
        collections.forEach { c -> GtListRow(c.name, icon = GtIcons.folder, onClick = { vm.moveTo(selection, c.id); moveSheet = false }) }
        androidx.compose.material3.OutlinedTextField(name, { name = it.take(30) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("새 컬렉션 이름") })
        GtButton("새 컬렉션 만들고 이동", { vm.createCollection(name, selection); moveSheet = false }, Modifier.fillMaxWidth(), enabled = name.isNotBlank())
    }
    if (statusSheet) StatusSheet(settings, spent, bridge, onRecheck = vm::checkBridge, openSettings = { statusSheet = false; openSettings() }) { statusSheet = false }
}

private fun gutter(narrow: Boolean) = if (narrow) GtSpace.gutterNarrow else GtSpace.gutter

private data class CardArgs(
    val selection: Set<Long>,
    val selectedId: Long?,
    val vm: HomeViewModel,
    val requestDelete: (List<RecordingListItem>) -> Unit,
    val openDetail: (Long) -> Unit,
    val wifiWaiting: Boolean = false,
    val narrow: Boolean = false,
    val query: String = "",
    val searching: Boolean = false,
    val hits: Map<Long, SearchHit> = emptyMap(),
    val openResult: (Long, Long?, String) -> Unit = { id, _, _ -> openDetail(id) },
)

private fun LazyListScope.cards(rows: List<RecordingListItem>, a: CardArgs, processable: Boolean = false) {
    items(rows, key = { it.id }) { r ->
        val selecting = a.selection.isNotEmpty()
        val hit = if (a.searching) a.hits[r.id] else null
        LaunchedEffect(r.id, a.query, a.searching) { if (a.searching) a.vm.requestHit(r.id) }
        SwipeRow(
            enabled = !selecting,
            starred = r.starred,
            onDelete = { a.requestDelete(listOf(r)) },
            onStar = { a.vm.toggleStar(listOf(r.id)) },
        ) {
            RecordingCard(
                r,
                selecting = selecting,
                checked = r.id in a.selection,
                highlighted = r.id == a.selectedId,
                onClick = {
                    if (selecting) a.vm.toggleSelect(r.id)
                    else if (a.searching) a.openResult(r.id, hit?.tMs, a.query)
                    else a.openDetail(r.id)
                },
                onLongClick = { if (selecting) a.vm.toggleSelect(r.id) else a.vm.startSelection(r.id) },
                onStar = { a.vm.toggleStar(listOf(r.id)) },
                // A restored row without its audio cannot be transcribed (B5): no button, the detail screen links audio.
                onProcess = if (processable && !io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(r.mediaUri)) ({ a.vm.processSkipped(r.id) }) else null,
                wifiWaiting = a.wifiWaiting,
                narrow = a.narrow,
                searchQuery = if (a.searching) a.query else "",
                searchHit = hit,
            )
        }
        Spacer(Modifier.height(GtSpace.cardGap))
    }
}

/** Right→left: delete (asks first). Left→right: pin/unpin. Neither dismisses the row by itself. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeRow(enabled: Boolean, starred: Boolean, onDelete: () -> Unit, onStar: () -> Unit, content: @Composable () -> Unit) {
    val c = Gt.colors
    val state = rememberSwipeToDismissBoxState(confirmValueChange = { v ->
        when (v) {
            SwipeToDismissBoxValue.EndToStart -> onDelete()
            SwipeToDismissBoxValue.StartToEnd -> onStar()
            SwipeToDismissBoxValue.Settled -> Unit
        }
        false // always snap back; the dialog / star state decides what happens
    })
    SwipeToDismissBox(
        state,
        enableDismissFromStartToEnd = enabled,
        enableDismissFromEndToStart = enabled,
        backgroundContent = {
            val toDelete = state.dismissDirection == SwipeToDismissBoxValue.EndToStart
            val toStar = state.dismissDirection == SwipeToDismissBoxValue.StartToEnd
            Box(
                Modifier.fillMaxSize().clip(GtShapes.container)
                    .background(if (toDelete) c.error else if (toStar) c.warning else c.bgBody)
                    .padding(horizontal = GtSpace.xxl),
                contentAlignment = if (toDelete) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                if (toDelete) GtIcon(GtIcons.delete, "삭제", tint = c.onError)
                if (toStar) GtIcon(if (starred) GtIcons.star else GtIcons.starFilled, if (starred) "고정 해제" else "고정", tint = c.onWarning)
            }
        },
    ) { content() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecordingCard(
    r: RecordingListItem,
    selecting: Boolean,
    checked: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onStar: () -> Unit,
    onProcess: (() -> Unit)?,
    wifiWaiting: Boolean = false,
    narrow: Boolean = false,
    searchQuery: String = "",
    searchHit: SearchHit? = null,
) {
    val c = Gt.colors
    GtCard(selected = checked || highlighted, onClick = onClick, onLongClick = onLongClick) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(GtSpace.md)) {
            if (selecting) {
                GtIcon(if (checked) GtIcons.checkCircle else GtIcons.radioUnchecked, if (checked) "선택됨" else "선택 안 됨",
                    tint = if (checked) c.accent else c.textDisabled, modifier = Modifier.padding(top = 8.dp))
            } else {
                Box(Modifier.size(40.dp).clip(GtShapes.full).background(c.bgMuted), contentAlignment = Alignment.Center) {
                    GtIcon(Format.typeIcon(Format.effectiveType(r)), Format.effectiveType(r)?.labelKo, tint = c.textSecondary, size = 22.dp)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        r.title ?: r.displayName, style = Gt.type.h3.copy(fontSize = Gt.type.label.fontSize), color = c.textPrimary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    if (!selecting) Box(Modifier.size(32.dp).clip(GtShapes.full).clickable(onClick = onStar), contentAlignment = Alignment.Center) {
                        GtIcon(if (r.starred) GtIcons.starFilled else GtIcons.star, if (r.starred) "고정 해제" else "고정",
                            tint = if (r.starred) c.warning else c.textDisabled, size = 20.dp)
                    }
                }
                val meta = listOfNotNull(Format.relative(Format.recordedMs(r)), Format.duration(r.durationMs), r.counterpart?.takeIf { r.title == null })
                    .joinToString(" · ")
                val marks: @Composable () -> Unit = {
                    if (r.state != RecordingState.DONE) StateBadge(r.state, r.stateReason)
                    if (r.hasNote) GtIcon(GtIcons.editNote, "메모 있음", tint = c.textSecondary, size = 16.dp)
                }
                // Beside a recording there is little room: the date stays whole, and what does not fit goes to the next line.
                if (narrow) FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(GtSpace.s6), verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(meta, style = Gt.type.supporting.tnum(), color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.CenterVertically))
                    if (r.state != RecordingState.DONE || r.hasNote) Row(
                        Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(GtSpace.s6),
                    ) { marks() }
                } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GtSpace.s6)) {
                    Text(
                        meta, style = Gt.type.supporting.tnum(), color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    marks()
                }
                val line = if (r.state == RecordingState.DONE) r.summaryFirstLine
                else io.github.stopthinkingman.kirok.data.budget.WifiWait.displayReason(r.state, r.stateReason, wifiWaiting)
                    ?.let { io.github.stopthinkingman.kirok.ui.common.ReasonText.of(it).guide } ?: r.summaryFirstLine
                if (searchHit != null && searchQuery.isNotBlank()) {
                    SearchHitLine(searchHit, searchQuery, c.warningMuted)
                } else {
                    line?.let { Text(it, style = Gt.type.supporting, color = c.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                if (r.todoCount > 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    GtIcon(GtIcons.checkboxOn, null, tint = c.textSecondary, size = 16.dp)
                    Text("할 일 ${r.todoCount}", style = Gt.type.caption, color = c.textSecondary)
                }
                if (onProcess != null && !selecting) GtButton("처리하기", onProcess, variant = ButtonVariant.Secondary, size = ButtonSize.Sm)
            }
        }
    }
}

@Composable
private fun SearchHitLine(hit: SearchHit, query: String, highlight: androidx.compose.ui.graphics.Color) {
    val c = Gt.colors
    val label = when (hit.field) {
        HitField.TRANSCRIPT -> hit.tMs?.let { "전사 ${TranscriptFormatter.timestamp(it)}" } ?: "전사"
        HitField.SUMMARY -> "요약"
        HitField.NOTE -> "메모"
        HitField.MOMENT -> "표시·사진"
        HitField.TITLE -> "제목"
        HitField.SPEAKER_TAG -> "화자·태그"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = Gt.type.caption, color = c.textSecondary)
        if (hit.moreCount > 0) Text("외 ${hit.moreCount}곳", style = Gt.type.caption, color = c.textSecondary)
    }
    if (hit.snippet.isNotEmpty()) {
        val tokens = SearchQuery.tokens(query)
        val ranges = (if (hit.ranges.isNotEmpty()) hit.ranges else SearchHits.matchRanges(hit.snippet, tokens))
            .filter { it.first >= 0 && it.last < hit.snippet.length && it.first <= it.last }
            .sortedWith(compareBy({ it.first }, { it.last }))
        val annotated = buildAnnotatedString {
            var pos = 0
            for (range in ranges) {
                if (range.first < pos) continue
                if (range.first > pos) append(hit.snippet.substring(pos, range.first))
                withStyle(SpanStyle(fontWeight = FontWeight.Bold, background = highlight)) {
                    append(hit.snippet.substring(range.first, range.last + 1))
                }
                pos = range.last + 1
            }
            if (pos < hit.snippet.length) append(hit.snippet.substring(pos))
        }
        Text(annotated, style = Gt.type.supporting, color = c.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StatusLine(bridge: BridgeIndicator, onClick: () -> Unit) {
    val c = Gt.colors
    val (dot, label) = when (bridge) {
        BridgeIndicator.ONLINE -> c.success to "PC 연결됨"
        BridgeIndicator.OFFLINE -> c.error to "PC 오프라인"
        BridgeIndicator.CHECKING -> c.warning to "PC 확인 중"
        BridgeIndicator.NOT_CONFIGURED -> c.textDisabled to "PC 미연결"
    }
    Row(
        Modifier.fillMaxWidth().clip(GtShapes.element).clickable(onClick = onClick).padding(vertical = GtSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(GtShapes.full).background(dot))
        Spacer(Modifier.width(GtSpace.sm))
        Text(label, style = Gt.type.supporting, color = c.textSecondary)
    }
}

@Composable
private fun FilterRow(
    filter: HomeFilter, tags: List<String>, collectionLabel: String, collectionActive: Boolean, onCollection: () -> Unit, onChange: (HomeFilter) -> Unit,
) {
    LazyRow(
        Modifier.fillMaxWidth().padding(vertical = GtSpace.xs),
        horizontalArrangement = Arrangement.spacedBy(GtSpace.sm),
    ) {
        item { GtChip(collectionLabel, collectionActive, onCollection, leadingIcon = GtIcons.folder, trailingIcon = GtIcons.expandMore) }
        item { GtChip("전체", filter == HomeFilter.All, { onChange(HomeFilter.All) }) }
        item { GtChip("고정", filter == HomeFilter.Starred, { onChange(if (filter == HomeFilter.Starred) HomeFilter.All else HomeFilter.Starred) }, leadingIcon = GtIcons.starFilled) }
        items(listOf(RecordingType.CALL, RecordingType.MEETING, RecordingType.LECTURE, RecordingType.MEMO, RecordingType.INTERVIEW)) { t ->
            val sel = filter == HomeFilter.Type(t)
            GtChip(t.labelKo, sel, { onChange(if (sel) HomeFilter.All else HomeFilter.Type(t)) })
        }
        items(tags.take(12)) { tag ->
            val sel = filter == HomeFilter.Tag(tag)
            GtChip("#$tag", sel, { onChange(if (sel) HomeFilter.All else HomeFilter.Tag(tag)) })
        }
    }
}

/** The single most urgent warning (title, body, action). */
private fun banner(s: AppSettings): Triple<String, String, String>? {
    val stalled = s.onboardingDone && PeriodicScanWorker.isStalled(s.lastPeriodicRunMs, s.consentAtMs, System.currentTimeMillis())
    return when {
        s.transcribeNotReadyReason != null -> Triple("전사 설정이 필요합니다", s.transcribeNotReadyReason.orEmpty(), "설정 열기")
        stalled -> Triple("백그라운드 감지가 멈춰 있습니다", "배터리 '제한 없음'과 절전 예외 앱 설정을 확인해 주세요.", "설정 열기")
        else -> null
    }
}

@Composable
private fun SelectionBar(count: Int, onClose: () -> Unit, onSelectAll: () -> Unit, onMove: () -> Unit, onTranscribe: (() -> Unit)? = null) {
    val c = Gt.colors
    Row(
        Modifier.fillMaxWidth().background(c.bgSurface).statusBarsPadding().height(64.dp).padding(horizontal = GtSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GtIconButton(GtIcons.close, "선택 해제", onClose)
        Text("${count}개 선택", style = Gt.type.h3, color = c.textPrimary, modifier = Modifier.weight(1f))
        if (onTranscribe != null) GtButton("전사", onTranscribe, variant = ButtonVariant.Ghost, size = ButtonSize.Sm)
        GtButton("이동", onMove, variant = ButtonVariant.Ghost, size = ButtonSize.Sm)
        GtButton("전체 선택", onSelectAll, variant = ButtonVariant.Ghost, size = ButtonSize.Sm)
    }
}

@Composable
private fun SelectionActions(onStar: () -> Unit, onShare: () -> Unit, onDelete: () -> Unit, onAsk: (() -> Unit)? = null, onDeliver: (() -> Unit)? = null) {
    val c = Gt.colors
    Row(
        Modifier.fillMaxWidth().background(c.bgSurface).navigationBarsPadding().padding(horizontal = GtSpace.lg, vertical = GtSpace.sm),
        horizontalArrangement = Arrangement.spacedBy(GtSpace.sm),
    ) {
        GtButton("고정", onStar, Modifier.weight(1f), variant = ButtonVariant.Secondary, leadingIcon = GtIcons.star)
        GtButton("공유", onShare, Modifier.weight(1f), variant = ButtonVariant.Secondary, leadingIcon = GtIcons.share)
        if (onAsk != null) GtButton("질문", onAsk, Modifier.weight(1f), variant = ButtonVariant.Secondary, leadingIcon = GtIcons.autoAwesome)
        if (onDeliver != null) GtButton("PC 저장", onDeliver, Modifier.weight(1f), variant = ButtonVariant.Secondary)
        GtButton("삭제", onDelete, Modifier.weight(1f), variant = ButtonVariant.Destructive, leadingIcon = GtIcons.delete)
    }
}

@Composable
private fun StatusSheet(
    s: AppSettings,
    spent: Long,
    bridge: BridgeIndicator,
    onRecheck: () -> Unit,
    openSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val caps = s.bridgeCapabilities
    GtBottomSheet(onDismiss, title = "상태") {
        GtListGroup {
            GtListRow(
                "PC 브리지",
                subtitle = when (bridge) {
                    BridgeIndicator.ONLINE -> "연결됨" + if (caps.ask) " · AI 질문·마인드맵 지원" else " · 구 버전(업데이트 권장)"
                    BridgeIndicator.OFFLINE -> "PC가 꺼졌거나 Tailscale이 끊겼습니다 · 연결되면 요약을 이어서 합니다"
                    BridgeIndicator.CHECKING -> "확인 중…"
                    BridgeIndicator.NOT_CONFIGURED -> "연결하지 않음 · 요약에 필요합니다"
                },
                icon = GtIcons.computer,
                trailing = { GtButton("다시 확인", onRecheck, variant = ButtonVariant.Ghost, size = ButtonSize.Sm) },
            )
            GtListRow("이번 달 전사 비용", subtitle = "${Money.format(spent)} / 예산 ${Money.format(s.monthlyBudgetMicros)}", icon = GtIcons.graphicEq)
            GtListRow(
                "마지막 스캔",
                subtitle = if (s.lastScanMs > 0) Format.relative(s.lastScanMs) else "아직 없음",
                icon = GtIcons.sync,
            )
        }
        GtButton("설정 열기", openSettings, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
    }
}

/** 컬렉션 선택·관리 (§6.8): 전체 / collections / 미분류 / + 새 컬렉션. Deleting one keeps its recordings (미분류). */
@Composable
private fun CollectionSheet(
    collections: List<io.github.stopthinkingman.kirok.data.db.CollectionEntity>,
    current: io.github.stopthinkingman.kirok.data.organize.CollectionFilter,
    vm: HomeViewModel,
    onPick: (io.github.stopthinkingman.kirok.data.organize.CollectionFilter) -> Unit,
    onDismiss: () -> Unit,
) {
    var editing by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.db.CollectionEntity?>(null) }
    var name by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.db.CollectionEntity?>(null) }
    GtBottomSheet(onDismiss, "컬렉션") {
        fun mark(f: io.github.stopthinkingman.kirok.data.organize.CollectionFilter): @Composable () -> Unit = { if (current == f) Text("✓") }
        GtListRow("전체", onClick = { onPick(io.github.stopthinkingman.kirok.data.organize.CollectionFilter.All) }, trailing = mark(io.github.stopthinkingman.kirok.data.organize.CollectionFilter.All))
        collections.forEach { c ->
            val f = io.github.stopthinkingman.kirok.data.organize.CollectionFilter.Of(c.id)
            GtListRow(c.name, icon = GtIcons.folder, onClick = { onPick(f) }, trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (current == f) Text("✓")
                    GtIconButton(GtIcons.edit, "이름 바꾸기·삭제", { editing = c; name = c.name })
                }
            })
        }
        GtListRow("미분류", onClick = { onPick(io.github.stopthinkingman.kirok.data.organize.CollectionFilter.Unfiled) }, trailing = mark(io.github.stopthinkingman.kirok.data.organize.CollectionFilter.Unfiled))
        val e = editing
        androidx.compose.material3.OutlinedTextField(name, { name = it.take(30) }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(if (e == null) "새 컬렉션 이름" else "'${e.name}' 이름 바꾸기") })
        Row(horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            if (e == null) GtButton("+ 새 컬렉션", { vm.createCollection(name); name = "" }, enabled = name.isNotBlank())
            else {
                GtButton("이름 저장", { vm.renameCollection(e.id, name); editing = null; name = "" }, enabled = name.isNotBlank())
                GtButton("삭제", { confirmDelete = e }, variant = ButtonVariant.Destructive)
                GtButton("취소", { editing = null; name = "" }, variant = ButtonVariant.Ghost)
            }
        }
        Text("녹음 하나는 컬렉션 하나에만 들어갑니다.", style = MaterialTheme.typography.bodySmall)
    }
    confirmDelete?.let { c ->
        GtConfirmDialog("'${c.name}' 컬렉션을 삭제할까요?", "녹음은 삭제되지 않고 미분류로 돌아갑니다.", "삭제",
            { vm.deleteCollection(c.id); confirmDelete = null; editing = null; name = "" }, { confirmDelete = null })
    }
}

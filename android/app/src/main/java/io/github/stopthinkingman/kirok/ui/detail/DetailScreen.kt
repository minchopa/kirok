package io.github.stopthinkingman.kirok.ui.detail

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.stopthinkingman.kirok.voice.VoiceHint
import io.github.stopthinkingman.kirok.voice.VoiceHints
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.playback.PlaybackItem
import io.github.stopthinkingman.kirok.playback.PlaybackRules
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.ui.common.Format
import io.github.stopthinkingman.kirok.ui.common.StateBadge
import io.github.stopthinkingman.kirok.ui.theme.*
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.data.db.tagList
import io.github.stopthinkingman.kirok.data.export.*
import io.github.stopthinkingman.kirok.data.search.FindRules
import io.github.stopthinkingman.kirok.data.model.*
import io.github.stopthinkingman.kirok.ui.detail.ask.AskSheet
import io.github.stopthinkingman.kirok.ui.detail.mindmap.MindmapView
import androidx.compose.material3.*
import kotlinx.coroutines.launch
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.delay

private val SPEEDS = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(
    id: Long, settings: AppSettings, onBack: () -> Unit, openSettings: () -> Unit,
    initialJumpMs: Long? = null, initialQuery: String? = null, initialJumpPlay: Boolean = true,
    contentMax: Dp = GtSpace.maxContentWidth,
    onMap: (Boolean) -> Unit,
) {
    val vm: DetailViewModel = viewModel(key = "detail-$id", factory = DetailViewModel.factory(LocalContext.current.applicationContext as android.app.Application, id))
    val data by vm.data.collectAsState()
    val missing by vm.missing.collectAsState()
    val rawAliases by vm.aliases.collectAsState()
    val aiSpeakers by vm.aiSpeakers.collectAsState()
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var photoView by remember { mutableStateOf<String?>(null) }
    var sheet by rememberSaveable { mutableStateOf("") }
    var seed by rememberSaveable { mutableStateOf("") }
    var speakerFor by rememberSaveable { mutableStateOf<String?>(null) }
    var edited by remember { mutableStateOf<String?>(null) }
    if (edited != null) DisposableEffect(vm) { val done = vm.editing(io.github.stopthinkingman.kirok.data.library.WebEdit.TITLE); onDispose { done() } }
    var jump by remember { mutableStateOf<Long?>(null) }
    // M2 단어 등록 추천: snackbar [등록] and the one-time notice before the first registration.
    val snackbar = remember { SnackbarHostState() }
    val snackScope = rememberCoroutineScope()
    var termNotice by remember { mutableStateOf<Long?>(null) }
    var momentAt by rememberSaveable { mutableStateOf(0L) }
    var editingMoment by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.db.MomentEntity?>(null) }
    var calendarFor by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.calendar.CalendarDraft?>(null) }
    var findOpen by rememberSaveable(initialQuery) { mutableStateOf(!initialQuery.isNullOrBlank()) }
    var findQuery by rememberSaveable(initialQuery) { mutableStateOf(initialQuery.orEmpty()) }
    // Not saved: after a rotation the keyboard does not come back by itself.
    var findFocus by remember { mutableStateOf(false) }
    var findShown by remember { mutableStateOf(false) }
    var guessViewOpen by remember { mutableStateOf(false) }
    // Views of the transcript tab, kept here so that the magnifier can close them in the same step as it opens the find.
    var guessMode by rememberSaveable(id) { mutableStateOf(false) }
    var polishMode by rememberSaveable(id) { mutableStateOf(false) }

    LaunchedEffect(tab) { onMap(tab == 1) }
    var loaded by remember(id) { mutableStateOf(false) }
    LaunchedEffect(data != null) {
        if (data != null) loaded = true else if (loaded) onBack()
    }
    val d = data ?: run {
        GtScaffold("", navigationIcon = { GtBackButton(onBack) }) { padding ->
            // Nothing while it is read: that takes a moment, and only a recording that is gone needs words.
            if (missing) Text("삭제된 녹음입니다.", Modifier.padding(padding).padding(16.dp))
        }
        return
    }
    // The transcript tab always starts with the transcript itself.
    LaunchedEffect(tab, d.transcript == null) {
        if (tab != DetailUiRules.TRANSCRIPT_TAB || d.transcript == null) { guessMode = false; polishMode = false }
    }
    val r = d.rec
    val title = r.title ?: r.displayName
    val chips by vm.chips.collectAsState()
    val voiceHint by vm.voiceHint.collectAsState()
    val selectedChip by vm.selectedChip.collectAsState()
    val templates by vm.templates.collectAsState()
    val moments by vm.moments.collectAsState()
    val effective = d.effective
    val speakerIds = remember(effective) { io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.ids(effective) }
    val defaults = remember(speakerIds, rawAliases) { SpeakerLabels.defaults(speakerIds, rawAliases) }
    val aliases = remember(speakerIds, rawAliases) { SpeakerLabels.names(speakerIds, rawAliases) }
    val voiceFacts by vm.voiceFacts.collectAsState()
    val voiceProfiles by vm.voiceProfiles.collectAsState()
    val speakerItems = remember(effective, aliases, voiceFacts, voiceProfiles) {
        SpeakerStrip.items(io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.speakers(effective), aliases, voiceFacts, voiceProfiles.map { it.name }.toSet())
    }
    val hasTimedTranscript = !d.transcript?.words.isNullOrEmpty()
    val timedTranscriptState = rememberUpdatedState(hasTimedTranscript)
    val summary = remember(d, selectedChip) { (selectedChip?.result ?: d.summary)?.copy(title = title) }
    val exportTranscript = remember(d.transcript, effective) { d.transcript?.let { io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.toTranscript(it, effective) } }
    val polishedRows by vm.polished.collectAsState()
    val polishedMap = remember(effective, polishedRows) {
        io.github.stopthinkingman.kirok.data.polish.PolishRules.display(effective, polishedRows).filter { it.polished }.associate { it.utterance.wordStart to it.text }
    }
    val photoByName = remember(moments) { moments.mapNotNull { m -> m.photoPath?.let { it.substringAfterLast('/') to it } }.toMap() }
    val export = ExportInput(
        title, Format.recordedMs(r), r.durationMs, Format.effectiveType(r)?.labelKo, summary, exportTranscript, aliases, r.userNote, r.tagList,
        utterances = effective, polished = polishedMap,
        moments = moments.map { ExportMoment(it.tMs, it.text, it.photoPath?.substringAfterLast('/'), it.photoText) },
    )
    val exportChoices = remember(chips) { chips.mapNotNull { c -> c.result?.let { ExportSummaryChoice(c.row.templateName.ifBlank { it.type.labelKo }, it) } } }
    fun copy(text: String, label: String = "텍스트") {
        runCatching { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text)) }
            .onFailure { android.widget.Toast.makeText(context, "파일로 저장해 주세요", android.widget.Toast.LENGTH_SHORT).show() }
    }
    fun ask(text: String) {
        if (!settings.bridgeConfigured) openSettings()
        else { seed = text; sheet = "ask" }
    }
    fun close() { sheet = "" }
    val canAsk = DetailUiRules.showAskFab(d.transcript != null, settings.bridgeConfigured, tab, guessViewOpen)
    val askInHeader = DetailUiRules.askInHeader(androidx.compose.ui.platform.LocalDensity.current.fontScale)

    // ---- player: one app-wide media session (notification, lock screen, mini player).
    // Opening a recording never interrupts another one; it loads only on play or a jump.
    val missingAudio = io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(d.rec.mediaUri)
    val playback = remember { context.graph.playback }
    val now by playback.state.collectAsState()
    val isCurrent = now?.recordingId == r.id
    val playItem = PlaybackItem(
        r.id, r.mediaUri, title,
        PlaybackRules.subtitle(r.counterpart, aliases.values.toList(), Format.date(Format.recordedMs(r))), r.durationMs,
    )
    val linkAudio = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::linkAudio)
    }
    // Android 13+: ask once for notifications so the media controls show; playback works either way.
    val notifPermission = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    var idlePositionMs by remember(id) { mutableLongStateOf(0L) }
    var speed by remember { mutableFloatStateOf(now?.speed ?: 1f) }
    val positionMs = if (isCurrent) now?.positionMs ?: 0L else idlePositionMs
    val playing = isCurrent && now?.playing == true
    LaunchedEffect(isCurrent, now?.positionMs) { if (isCurrent) now?.let { idlePositionMs = it.positionMs } }
    fun startPlayback(fromMs: Long?) {
        if (missingAudio) return
        if (!playback.notificationAsked && androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            playback.notificationAsked = true
            runCatching { notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
        }
        playback.play(playItem, fromMs)
        playback.setSpeed(speed)
    }
    fun seek(ms: Long) = startPlayback(ms.coerceAtLeast(0))

    // Cross-recording citation (§6.7): open at that utterance once the recording is loaded.
    var jumped by rememberSaveable(id) { mutableStateOf(false) }
    LaunchedEffect(vm) {
        if (initialJumpMs != null && !jumped) {
            jumped = true
            if (initialJumpPlay) seek(initialJumpMs)
            else if (!playing) idlePositionMs = initialJumpMs.coerceAtLeast(0)
            jump = initialJumpMs
            val switch = if (!initialQuery.isNullOrBlank()) {
                DetailUiRules.switchToTranscriptOnSearch(initialQuery, d.transcript != null)
            } else {
                DetailUiRules.switchToTranscriptOnJump(timedTranscriptState.value)
            }
            if (switch) tab = 2
        } else if (!jumped) {
            jumped = true
            if (DetailUiRules.switchToTranscriptWithoutTime(initialQuery, d.transcript?.text)) tab = 2
        }
        vm.events.collect { e ->
            when (e) {
                is DetailEvent.Message -> android.widget.Toast.makeText(context, e.text, android.widget.Toast.LENGTH_SHORT).show()
                is DetailEvent.SuggestTerm -> snackScope.launch {
                    val res = snackbar.showSnackbar(
                        io.github.stopthinkingman.kirok.data.guess.TermSuggestRules.prompt(e.misheard, e.term),
                        actionLabel = "등록", withDismissAction = true, duration = SnackbarDuration.Long,
                    )
                    if (res == SnackbarResult.ActionPerformed) {
                        if (vm.settings.value?.termNoticeShown == true) vm.addSuggestedTerm(e.id) else termNotice = e.id
                    }
                }
                is DetailEvent.JumpTo -> {
                    seek(e.ms); jump = e.ms
                    if (DetailUiRules.switchToTranscriptOnJump(timedTranscriptState.value)) tab = 2
                }
            }
        }
    }
    termNotice?.let { sid ->
        GtConfirmDialog(
            "용어집에 등록", io.github.stopthinkingman.kirok.data.guess.TermSuggestRules.NOTICE, "등록",
            { vm.addSuggestedTerm(sid); termNotice = null }, { termNotice = null },
            icon = GtIcons.info, destructive = false,
        )
    }
    GtScaffold("", large = false, snackbarHostState = snackbar, navigationIcon = { GtBackButton(onBack) }, actions = {
        GtIconButton(if (r.starred) GtIcons.starFilled else GtIcons.star, "고정", { vm.toggleStar() })
        if (DetailUiRules.showFind(d.transcript != null)) GtIconButton(GtIcons.search, DetailUiRules.FIND_LABEL, {
            val press = DetailUiRules.pressFind(tab, findOpen, findShown)
            tab = press.tab
            if (press.original) { guessMode = false; polishMode = false }
            findOpen = press.open
            findFocus = press.focus
            if (!press.open) findQuery = ""
        })
        GtIconButton(GtIcons.share, "공유", { sheet = "export" })
        Box {
            GtIconButton(GtIcons.moreVert, "더보기", { menu = true })
            DropdownMenu(menu, { menu = false }) {
                if (d.transcript != null) DropdownMenuItem({ Text("요약 추가") }, { menu = false; sheet = "template" })
                if (d.transcript?.words?.isNotEmpty() == true) {
                    DropdownMenuItem({ Text("찾아 바꾸기") }, { menu = false; sheet = "replace" })
                    DropdownMenuItem({ Text("화자 관리") }, { menu = false; sheet = "speakers" })
                }
                DropdownMenuItem({ Text("내 메모") }, { menu = false; sheet = "note" })
                val noSink = r.id.toString() in settings.noSinkIds
                DropdownMenuItem({ Text((if (noSink) "✓ " else "") + "이 녹음은 PC 자동 저장 제외") }, { menu = false; vm.setNoSink(!noSink) })
                if (settings.bridgeConfigured && d.summary != null) DropdownMenuItem({ Text("PC에 다시 저장") }, { menu = false; vm.deliverToSinks() })
                DropdownMenuItem({ Text(if (r.askExcluded) "전체 질문에 다시 포함" else "전체 질문에서 제외") }, { menu = false; vm.setAskExcluded(!r.askExcluded) })
                DropdownMenuItem({ Text("내보내기") }, { menu = false; sheet = "export" })
                DropdownMenuItem({ Text("복사") }, { menu = false; copy(ExportFormatter.plainText(export)) })
                DropdownMenuItem({ Text(if (vm.canDelete) "삭제" else "처리 후 삭제 가능", color = if (vm.canDelete) Gt.colors.textRed else Gt.colors.textDisabled) }, { menu = false; sheet = "delete" }, enabled = vm.canDelete)
            }
        }
    }, bottomBar = {
        if (missingAudio) {
            Row(Modifier.gtContentWidth(contentMax).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // The label keeps its full one-line width; the buttons take what is left and scroll sideways on very narrow screens.
                Text(io.github.stopthinkingman.kirok.data.backup.RestoredAudio.MISSING_LABEL, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1, softWrap = false)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        val pad = PaddingValues(horizontal = 8.dp)
                        TextButton(onClick = { linkAudio.launch(arrayOf("audio/*")) }, contentPadding = pad) { Text("파일 연결", maxLines = 1, softWrap = false) }
                        if (settings.bridgeConfigured && settings.bridgeCapabilities.backupAudio)
                            TextButton(onClick = vm::fetchAudio, contentPadding = pad) { Text("백업에서 받기", maxLines = 1, softWrap = false) }
                    }
                }
            }
        } else GtPlayerBar(positionMs, if (isCurrent) now?.durationMs ?: r.durationMs else r.durationMs, playing, speed, {
            if (isCurrent) playback.toggle(playItem)
            else startPlayback(idlePositionMs.takeIf { it < r.durationMs || r.durationMs <= 0 } ?: 0L)
        }, { if (isCurrent) playback.seekTo(it) else idlePositionMs = it.coerceAtLeast(0) }, {
            if (isCurrent) playback.skip(it) else idlePositionMs = PlaybackRules.skipTarget(idlePositionMs, it, r.durationMs)
        }, {
            speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]
            if (isCurrent) playback.setSpeed(speed)
        }, Modifier.gtContentWidth(contentMax), marks = moments.map { it.tMs },
            onMark = { vm.addMoment(positionMs, null) }, onMarkLong = { momentAt = positionMs; sheet = "moment" },
            momentCount = moments.size, onMoments = { sheet = "moments" })
    }, floatingActionButton = {
        if (canAsk && !askInHeader)
            ExtendedFloatingActionButton({ ask("") }, containerColor = Gt.colors.accent, contentColor = Gt.colors.onAccent) { Text("✦ AI에게 질문") }
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
        val cramped = DetailUiRules.cramped(maxHeight.value, LocalDensity.current.fontScale)
        val page = rememberScrollState()
        val viewport = maxHeight
        // Up: first the header leaves, then the tab scrolls. Down: the tab first, as nested scrolling does by itself.
        val headerFirst = remember(page) { object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (available.y < 0) Offset(0f, -page.dispatchRawDelta(-available.y)) else Offset.Zero
        } }
        // A line that was jumped to, a search or a running playback is about the tab, not about the header.
        LaunchedEffect(cramped, jump, findOpen, playing) { if (cramped && (jump != null || findOpen || playing)) page.animateScrollTo(page.maxValue) }
        val tight = maxWidth / LocalDensity.current.fontScale < 300.dp
        val stripMax = maxHeight * 0.3f
        val tabs: @Composable () -> Unit = { GtSegmented(listOf("요약", "마인드맵", "전사문"), tab, { tab = it }, if (cramped) Modifier else Modifier.padding(horizontal = 16.dp)) }
        Column(Modifier.fillMaxSize().then(if (cramped) Modifier.verticalScroll(page) else Modifier).then(if (tab == 1) Modifier else Modifier.gtContentWidth(contentMax))) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                if (edited == null) Text(title, Modifier.clickable { edited = title }, style = Gt.type.h2, maxLines = if (tight) 3 else 1, overflow = TextOverflow.Ellipsis)
                else OutlinedTextField(edited.orEmpty(), { edited = it }, singleLine = true, trailingIcon = {
                    GtIconButton(GtIcons.check, "제목 저장", { vm.setTitle(edited.orEmpty()); edited = null })
                })
                if (tab == 1 && cramped) tabs()
                if (tab != 1) {
                    if (canAsk && askInHeader) AssistChip({ ask("") }, { Text("✦ AI에게 질문") })
                    Text(listOfNotNull(export.typeLabel, Format.date(Format.recordedMs(r)), Format.duration(r.durationMs)).joinToString(" · "), style = Gt.type.caption)
                    // On a low screen the tabs come before what may be scrolled for.
                    if (cramped) tabs()
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        val collections by vm.collections.collectAsState()
                        AssistChip({ sheet = "collection" }, { Text("📁 " + (collections.firstOrNull { it.id == r.collectionId }?.name ?: "미분류")) })
                        r.tagList.forEach { tag -> AssistChip({ sheet = "tags" }, { Text("#$tag") }) }
                        TextButton({ sheet = "tags" }) { Text("+ 태그") }
                    }
                    voiceHint?.let { hint ->
                        var textDp by remember { mutableFloatStateOf(0f) }
                        val density = LocalDensity.current
                        Row(Modifier.padding(bottom = if (speakerItems.isEmpty()) DetailUiRules.hintGap(textDp).dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
                            AssistChip(
                                { when (hint) {
                                    is VoiceHint.OneTap -> vm.acceptVoiceChip(hint.chip)
                                    is VoiceHint.WhoIsMe -> sheet = "me"
                                    is VoiceHint.NameThem -> sheet = "speakers"
                                } },
                                { Text(when (hint) {
                                    is VoiceHint.OneTap -> "${hint.chip.name} 목소리로 기억하기"
                                    is VoiceHint.WhoIsMe -> "어느 쪽이 나인가요?"
                                    is VoiceHint.NameThem -> hint.text
                                }, onTextLayout = { textDp = it.size.height / density.density }) },
                                Modifier.weight(1f, fill = false),
                                leadingIcon = { GtIcon(GtIcons.recordVoiceOver, null, tint = Gt.colors.textAccent, size = 18.dp) },
                            )
                            if (hint.closable) GtIconButton(GtIcons.close, "이 안내 닫기", { vm.closeVoiceHint() }, tint = Gt.colors.textSecondary, iconSize = 18.dp)
                        }
                    }
                }
                // On a low screen the map keeps the room it has.
                if (speakerItems.isNotEmpty() && !(tab == 1 && cramped)) {
                    val font = LocalDensity.current.fontScale
                    SpeakerStripRow(
                        speakerItems, count = tab == 1 || voiceHint !is VoiceHint.NameThem, wrap = !cramped && SpeakerStrip.wraps(speakerItems.size, viewport.value, font),
                        onAll = { sheet = "speakers" }, onSpeaker = { speakerFor = it; sheet = "speaker" },
                        Modifier.padding(bottom = DetailUiRules.hintGap(20 * font).dp),
                    )
                }
            }
            if (!cramped) tabs()
            val wifiWaiting by vm.wifiWaiting.collectAsState()
            val canRestart by vm.canRestart.collectAsState()
            // A long reason (what a server said) would push the button and the tab itself off a small screen.
            val why = if (r.state == RecordingState.DONE) null else io.github.stopthinkingman.kirok.data.budget.WifiWait.displayReason(r.state, r.stateReason, wifiWaiting)
            val flowing = cramped || DetailUiRules.longReason(why, LocalDensity.current.fontScale)
            val strip: @Composable () -> Unit = {
                StatusStrip(settings, d, onRetry = vm::retry, onProcess = vm::process, onRestart = if (canRestart) ({ vm.restart(); Unit }) else null, why = why, actionFirst = flowing)
            }
            // Flowing: it scrolls with the summary, or by itself above the other tabs, with its button on top.
            if (!flowing) strip()
            else if (tab != 0) Column(Modifier.heightIn(max = stripMax).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) { strip() }
            if (d.transcript != null && !settings.bridgeConfigured)
                TextButton(openSettings) { Text("PC 브리지를 연결하면 질문할 수 있습니다") }
            Column(if (cramped) Modifier.height(viewport).nestedScroll(headerFirst) else Modifier.weight(1f)) {
            when (tab) {
                0 -> SummaryTab(r.id, summary, DetailUiRules.noSummary(why != null, r.stateReason, d.transcript != null), r.userNote, vm, chips, selectedChip, moments, effective,
                    hasTimedTranscript = hasTimedTranscript,
                    lead = strip.takeIf { flowing },
                    onAdd = { sheet = "template" }, onPhoto = { rel -> photoView = rel },
                    onOpenMoments = { sheet = "moments" }, onEditMoment = { editingMoment = it },
                    onCopy = { item -> copy(item, "할 일") }, onCalendar = { calendarFor = it }) { sheet = "note" }
                1 -> if (summary == null) Text("요약이 완료되면 마인드맵이 표시됩니다.", Modifier.padding(16.dp))
                else {
                    if (summary.mindmap == null) TextButton({ sheet = "ai" }, enabled = settings.bridgeCapabilities.mindmap) {
                        Text(if (settings.bridgeCapabilities.mindmap) "AI 마인드맵 만들기" else "로컬 마인드맵 · AI는 브리지 업데이트 필요")
                    }
                    MindmapView(remember(summary) { MindmapBuilder.forSummary(summary) }, { sheet = "map" }, ::ask, ::copy, vm::jumpTo)
                }
                2 -> TranscriptTab(
                    d.transcript, d.rec.durationMs, effective, moments, aliases, positionMs, playing, ::seek, vm, ::copy, ::ask, jump,
                    findOpen = findOpen, findQuery = findQuery,
                    onFindQueryChange = { findQuery = it },
                    onFindClose = { findOpen = false; findQuery = ""; findFocus = false },
                    findFocus = findFocus, onFindFocused = { findFocus = false }, onFindShown = { findShown = it },
                    onGuessViewOpen = { guessViewOpen = it },
                    guessMode = guessMode, onGuessMode = { guessMode = it },
                    polishMode = polishMode, onPolishMode = { polishMode = it },
                ) { jump = null }
            }
            }
        }
        }
    }
    when (sheet) {
        "note" -> NoteSheet(r.userNote.orEmpty(), vm, ::close)
        "collection" -> GtBottomSheet(::close, "컬렉션") {
            val collections by vm.collections.collectAsState()
            GtListRow("미분류", onClick = { vm.moveToCollection(null); close() }, trailing = { if (r.collectionId == null) Text("✓") })
            collections.forEach { c -> GtListRow(c.name, onClick = { vm.moveToCollection(c.id); close() }, trailing = { if (r.collectionId == c.id) Text("✓") }) }
            if (collections.isEmpty()) Text("홈의 컬렉션 메뉴에서 만들 수 있습니다.", style = MaterialTheme.typography.bodySmall)
        }
        "tags" -> TagSheet(vm, r.tagList, ::close)
        "ask" -> AskSheet(vm, settings, seed, ::close)
        "export", "map" -> ExportSheet(
            export, if (sheet == "map") ExportScope.MINDMAP else ExportScope.ALL, ::copy, ::close,
            choices = exportChoices,
            selectedChoice = chips.filter { it.result != null }.indexOfFirst { it.row.id == selectedChip?.row?.id }.coerceAtLeast(0),
            photoFile = { n -> photoByName[n]?.let(vm::photoFile) },
        )
        "template" -> TemplateSheet(settings, selectedChip?.row?.templateKey, chips.map { it.row.templateKey }.toSet(), templates, ::close) { k, p, m -> vm.requestSummary(k, p, m) }
        "ai" -> GtBottomSheet(::close, "AI 마인드맵 만들기") {
            Text("선택한 요약을 마인드맵과 함께 다시 만듭니다. 성공하면 바뀌고, PC가 꺼져 있으면 기다립니다.")
            Button({
                val key = selectedChip?.row?.templateKey ?: io.github.stopthinkingman.kirok.data.templates.TemplateKey.of(summary?.type ?: r.summaryTemplate).key
                vm.requestSummary(key, selectedChip?.row?.requestedProvider ?: r.summaryProvider, true); close()
            }) { Text("다시 만들기") }
        }
        "replace" -> FindReplaceSheet(effective, vm, ::close)
        "speakers", "speaker" -> SpeakerSheet(remember(d.transcript) { d.transcript?.let(io.github.stopthinkingman.kirok.data.diarize.TranscriptKey::of).orEmpty() }, effective, rawAliases, defaults, aiSpeakers, r.counterpart, vm, ::close,
            only = speakerFor.takeIf { sheet == "speaker" }, onAll = { sheet = "speakers" },
            play = if (missingAudio) null else SpeakerPlay(positionMs.takeIf { playing }, ::seek) { playback.toggle(playItem) })
        // What was asked when it opened: the hint is gone as soon as the names are saved.
        "me" -> {
            val asked = remember { voiceHint as? VoiceHint.WhoIsMe }
            // Separated again meanwhile: both sides are other speakers now, and the question is asked anew.
            if (asked != null && VoiceHints.stands(asked, effective.mapNotNull { it.speaker })) WhoIsMeSheet(asked, r.mediaUri, vm::registerPair, ::close)
            else LaunchedEffect(Unit) { close() }
        }
        "moment" -> MomentSheet(momentAt, vm, ::close)
        "moments" -> MomentsSheet(
            moments, effective, hasTimedTranscript, positionMs,
            onSeek = ::seek,
            onPhoto = { rel -> close(); photoView = rel },
            onEdit = { editingMoment = it; close() },
            onDismiss = ::close,
        )
        "delete" -> GtConfirmDialog("‘$title’을 목록에서 삭제할까요?", "휴지통으로 옮깁니다. 30일 동안 복원할 수 있고, 그 뒤에는 전사문, 요약, 메모, 대화와 공유로 가져온 사본이 완전히 삭제됩니다. 원본 파일은 남고, 자동으로 다시 나타나지 않습니다.", "삭제", { vm.delete(); close() }, ::close)
    }

    photoView?.let { rel -> PhotoViewer(vm.photoFile(rel)) { photoView = null } }
    editingMoment?.let { m -> MomentEditSheet(m, vm) { editingMoment = null } }
    calendarFor?.let { item -> CalendarDraftSheet(item) { calendarFor = null } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TagSheet(vm: DetailViewModel, tags: List<String>, close: () -> Unit) {
    val all by vm.allTags.collectAsState()
    var input by remember { mutableStateOf("") }
    DisposableEffect(vm) { val done = vm.editing(io.github.stopthinkingman.kirok.data.library.WebEdit.TAGS); onDispose { done() } }
    GtBottomSheet(close, "태그 · ${tags.size}/10") {
        tags.forEach { tag -> AssistChip({ vm.setTags(tags - tag) }, { Text("#$tag ×") }) }
        if (tags.size < 10) {
            OutlinedTextField(input, { input = it }, singleLine = true, label = { Text("태그 추가") })
            Button({ vm.setTags(tags + input); input = "" }, enabled = input.isNotBlank()) { Text("추가") }
            all.filter { it !in tags && it.contains(input, true) }.take(8).forEach { tag ->
                TextButton({ vm.setTags(tags + tag); input = "" }) { Text(tag) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusStrip(settings: AppSettings, d: DetailData, onRetry: () -> Unit, onProcess: () -> Unit, onRestart: (() -> Unit)?, why: String?, actionFirst: Boolean = false) {
    val r = d.rec
    if (r.state == RecordingState.DONE) return
    var asking by remember { mutableStateOf(false) }
    if (asking && onRestart != null) GtConfirmDialog(
        "처음부터 다시 보낼까요?",
        "이미 전사한 부분도 버리고 녹음 전체를 다시 보냅니다. 요금이 또 들 수 있습니다 (예상 ${settings.costLabel(settings.sttBudget.estimateMicros(r.durationMs))}).",
        "처음부터 다시", { asking = false; onRestart() }, { asking = false }, icon = GtIcons.replay,
    )
    val action: @Composable () -> Unit = {
        when (r.state) {
            RecordingState.NEEDS_ACTION, RecordingState.RETRYING, RecordingState.SUMMARY_PENDING -> {
                TextButton(onClick = onRetry) { Text(if (r.state == RecordingState.SUMMARY_PENDING) "지금 요약" else "다시 시도") }
                if (onRestart != null) TextButton(onClick = { asking = true }) { Text("처음부터 다시") }
            }
            RecordingState.SKIPPED, RecordingState.DETECTED -> if (!io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(r.mediaUri)) TextButton(onClick = onProcess) {
                Text("처리하기 (예상 ${settings.costLabel(settings.sttBudget.estimateMicros(r.durationMs))})")
            }
            else -> Unit
        }
    }
    val text: @Composable (Modifier) -> Unit = { m -> why?.let { ReasonLines(it, m) } }
    Column(Modifier.fillMaxWidth().padding(horizontal = if (actionFirst) 0.dp else 16.dp, vertical = 4.dp)) {
        if (actionFirst) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.align(Alignment.CenterVertically)) { StateBadge(r.state, r.stateReason) }
                action()
            }
            text(Modifier)
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StateBadge(r.state, r.stateReason)
            text(Modifier.weight(1f))
        }
        action()
    }
}

/** What a reason means and what to do; the server's own words, mostly English, only when asked for. */
@Composable
private fun ReasonLines(reason: String, modifier: Modifier) {
    val parts = remember(reason) { io.github.stopthinkingman.kirok.ui.common.ReasonText.of(reason) }
    // By its text: a saved "open" would be restored for the reason of another recording too.
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    val open = opened == reason
    Column(modifier) {
        Text(parts.guide, style = MaterialTheme.typography.bodySmall)
        parts.server?.let { said ->
            TextButton({ opened = if (open) null else reason }, contentPadding = PaddingValues(0.dp)) { Text(if (open) "서버 응답 접기" else "서버 응답 보기") }
            if (open) Text(said, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryTab(
    recordingId: Long,
    s: SummaryResult?, missing: String?, note: String?, vm: DetailViewModel,
    chips: List<SummaryChip>, selected: SummaryChip?, moments: List<io.github.stopthinkingman.kirok.data.db.MomentEntity>,
    utterances: List<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance>,
    hasTimedTranscript: Boolean,
    lead: (@Composable () -> Unit)?,
    onAdd: () -> Unit, onPhoto: (String) -> Unit, onOpenMoments: () -> Unit, onEditMoment: (io.github.stopthinkingman.kirok.data.db.MomentEntity) -> Unit,
    onCopy: (String) -> Unit, onCalendar: (io.github.stopthinkingman.kirok.data.calendar.CalendarDraft) -> Unit,
    edit: () -> Unit,
) {
    var todoMenu by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        lead?.invoke()
        if (chips.isNotEmpty()) {
            val wifiWaiting by vm.wifiWaiting.collectAsState()
            SummaryChipsRow(chips, selected, { vm.selectedSummary.value = it.row.id }, onAdd, vm::setPrimary, vm::regenerate, vm::deleteSummary, wifiWaiting)
            val separationJob by vm.separationJob.collectAsState()
            SummaryStaleNotice(selected, moments.size, separationJob, vm::regenerate)
        }
        val directCounts = remember(moments, note) {
            io.github.stopthinkingman.kirok.data.moments.MomentRules.directCounts(
                moments.map { io.github.stopthinkingman.kirok.data.moments.MomentRules.kind(it.text, it.photoPath) },
                hasNote = !note.isNullOrBlank(),
            )
        }
        val memoCount = directCounts.memo
        val markCount = directCounts.mark
        val coverage = io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner.notesCoverage(moments, note)
        var directToggled by rememberSaveable(recordingId) { mutableStateOf<Boolean?>(null) }
        var hadContent by rememberSaveable(recordingId) { mutableStateOf(memoCount > 0 || markCount > 0) }
        LaunchedEffect(memoCount, markCount) {
            val has = memoCount > 0 || markCount > 0
            if (has && !hadContent && directToggled == null) directToggled = true
            hadContent = has
        }
        val directOpen = directToggled ?: (s == null)
        if (memoCount == 0 && markCount == 0) {
            GtCard(Modifier.fillMaxWidth(), onClick = { if (directToggled == null) directToggled = true; edit() }) {
                Text("+ 메모 추가", style = Gt.type.supporting)
            }
        } else {
            GtCard(Modifier.fillMaxWidth(), onClick = { directToggled = !directOpen }) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .semantics { contentDescription = if (directOpen) "직접 작성 접기" else "직접 작성 펼치기" },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GtIcon(GtIcons.edit, null, tint = Gt.colors.textSecondary, size = 20.dp)
                    FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("직접 작성", Modifier.align(Alignment.CenterVertically), style = Gt.type.supporting)
                        Text("메모 $memoCount · 표시 $markCount", Modifier.align(Alignment.CenterVertically), style = Gt.type.caption, color = Gt.colors.textSecondary)
                    }
                    GtIcon(if (directOpen) GtIcons.expandLess else GtIcons.expandMore, null, tint = Gt.colors.textSecondary, size = 22.dp)
                }
            }
            io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner.notesCoverageNotice(coverage)?.let { notice ->
                Text(notice, style = Gt.type.caption, color = Gt.colors.textSecondary)
            }
            if (directOpen) {
                GtCard(Modifier.fillMaxWidth(), onClick = edit) {
                    Text(if (note.isNullOrBlank()) "+ 메모 추가" else "내 메모", style = Gt.type.supporting)
                    if (!note.isNullOrBlank()) Text(note)
                }
                if (moments.isNotEmpty()) MomentsCard(moments, utterances, hasTimedTranscript, vm, onPhoto, onOpenMoments, onEditMoment)
            }
        }
        val checks by vm.checkedTodos.collectAsState()
        if (s == null) {
            missing?.let { Text(it) }
            return@Column
        }
        val aiName = selected?.row?.templateName?.takeIf { it.isNotBlank() } ?: s.type.labelKo
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GtIcon(GtIcons.autoAwesome, null, tint = Gt.colors.textAccent, size = 20.dp)
            Column(Modifier.weight(1f)) {
                Text("AI 요약 · $aiName", style = MaterialTheme.typography.titleSmall)
                Text("AI가 만든 내용이라 틀릴 수 있습니다", style = Gt.type.caption, color = Gt.colors.textSecondary)
            }
        }
        SectionCard("핵심 요약") {
            Text(s.summary)
            EvidenceChip(s.evidenceFor("summary"), utterances, vm::jumpTo)
        }
        s.call?.let { c -> listOfNotNull(c.counterpart, c.purpose).forEach { Text(it) } }
        s.memo?.body?.let { SectionCard("본문") { Text(it) } }
        s.brief?.oneLiner?.let { SectionCard("한 줄 결론") { Text(it) } }
        s.interview?.interviewee?.let { SectionCard("인터뷰 대상") { Text(it) } }
        if (s.events.isNotEmpty()) EventsCard(s.events, onCalendar)
        s.sections().forEach { section ->
            SectionCard(section.title) {
                section.items.forEachIndexed { i, item ->
                    val key = io.github.stopthinkingman.kirok.data.library.LibraryDocs.todoKey(section.title, item)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (section.isTodo) Checkbox(key in checks, { vm.toggleTodo(key) })
                        Text(if (section.isTodo) item else "• $item", Modifier.weight(1f))
                        EvidenceChip(s.evidenceFor(section, i), utterances, vm::jumpTo)
                        if (section.isTodo) Box {
                            GtIconButton(GtIcons.moreVert, "더보기", { todoMenu = key })
                            DropdownMenu(todoMenu == key, { todoMenu = null }) {
                                if (key !in checks) DropdownMenuItem({ Text("일정 만들기") }, { todoMenu = null; onCalendar(io.github.stopthinkingman.kirok.data.calendar.CalendarDraft.ofTodo(item)) })
                                DropdownMenuItem({ Text("복사") }, { todoMenu = null; onCopy(item) })
                            }
                        }
                    }
                }
            }
        }
        if (s.keywords.isNotEmpty()) Text(s.keywords.joinToString(" ") { "#$it" }, color = Gt.colors.textAccent)
        Spacer(Modifier.height(72.dp))
    }
}

/** Appointments: a known date goes straight to the calendar app, any other asks for the date first. */
@Composable
private fun EventsCard(
    events: List<io.github.stopthinkingman.kirok.data.model.SummaryEvent>,
    onDraft: (io.github.stopthinkingman.kirok.data.calendar.CalendarDraft) -> Unit,
) {
    val context = LocalContext.current
    SectionCard(SummaryResult.EVENTS_TITLE) {
        events.forEachIndexed { i, e ->
            if (i > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Gt.colors.border)
            Text(e.title, style = Gt.type.label)
            if (e.timeText.isNotEmpty()) Text(e.timeText, style = Gt.type.supporting)
            if (e.note.isNotEmpty()) Text(e.note, style = Gt.type.supporting, color = Gt.colors.textSecondary)
            // On a line of its own: with a large font on a narrow screen it wraps and is not cut off.
            GtButton("캘린더에 추가", {
                val entry = io.github.stopthinkingman.kirok.data.calendar.CalendarEntry.of(e, java.time.ZoneId.systemDefault())
                if (entry == null) onDraft(io.github.stopthinkingman.kirok.data.calendar.CalendarDraft.ofEvent(e))
                else io.github.stopthinkingman.kirok.util.CalendarIntents.launch(context, entry, clipLabel = "일정")
            }, Modifier.padding(top = 4.dp), variant = ButtonVariant.Secondary)
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    GtCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TranscriptTab(
    t: Transcript?,
    durationMs: Long,
    eff: List<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance>,
    moments: List<io.github.stopthinkingman.kirok.data.db.MomentEntity>,
    aliases: Map<String, String>,
    positionMs: Long,
    playing: Boolean,
    onSeek: (Long) -> Unit,
    vm: DetailViewModel, copy: (String) -> Unit, ask: (String) -> Unit, jump: Long?,
    findOpen: Boolean, findQuery: String, onFindQueryChange: (String) -> Unit, onFindClose: () -> Unit,
    findFocus: Boolean, onFindFocused: () -> Unit, onFindShown: (Boolean) -> Unit,
    onGuessViewOpen: (Boolean) -> Unit,
    guessMode: Boolean, onGuessMode: (Boolean) -> Unit, polishMode: Boolean, onPolishMode: (Boolean) -> Unit,
    consumed: () -> Unit,
) {
    if (t == null) {
        Text("아직 전사문이 없습니다.", Modifier.padding(16.dp)); return
    }
    // M2 추측 보정: only PENDING rows made for the current text are shown; nothing reaches the transcript until accepted.
    val pendingGuesses by vm.pendingGuesses.collectAsState()
    val guesses = remember(pendingGuesses, eff) { io.github.stopthinkingman.kirok.data.guess.GuessStore.visible(pendingGuesses, eff) }
    val guessViewOpen = guessMode && !polishMode
    // Tell the screen so it can hide the ask FAB over the guess bar; leaving the tab clears it.
    DisposableEffect(guessViewOpen) { onGuessViewOpen(guessViewOpen); onDispose { onGuessViewOpen(false) } }
    if (guessViewOpen) {
        val settingsNow by vm.settings.collectAsState()
        val correctProgress by vm.correctProgress.collectAsState()
        val correct = io.github.stopthinkingman.kirok.data.correct.CorrectRules.button(
            hasTranscript = eff.any { it.text.isNotBlank() },
            bridgeConfigured = settingsNow?.bridgeConfigured == true,
            bridgeCorrect = settingsNow?.bridgeCapabilities?.correct == true,
            progress = correctProgress,
        )
        GuessView(
            eff, guesses, aliases, timed = t.words.isNotEmpty(),
            onAccept = vm::acceptGuesses, onReject = vm::rejectGuesses, onSeek = onSeek,
            back = { onGuessMode(false) },
            onPolish = if (t.words.isNotEmpty()) ({ onGuessMode(false); onPolishMode(true) }) else null,
            correct = correct, onCorrect = { vm.startCorrect(eff) }, onCancelCorrect = vm::cancelCorrect,
        )
        return
    }
    val findResult = remember(eff, findQuery) {
        if (findQuery.isBlank()) FindRules.Result(emptyList(), emptyMap()) else FindRules.find(eff, findQuery)
    }
    var findIndex by remember(eff, findQuery) { mutableStateOf(if (findResult.hits.isEmpty()) null else 0) }
    val activeFind = findOpen && findQuery.isNotBlank()
    val findHighlight = Gt.colors.warningMuted
    // M2.1 B: the current match differs by more than color: bold + strong background + its own underline; the other
    // matches are light background + underline, normal weight.
    val findOther = SpanStyle(background = findHighlight, textDecoration = TextDecoration.Underline)
    val findCurrent = SpanStyle(background = Gt.colors.warning, color = Gt.colors.onWarning, textDecoration = TextDecoration.Underline, fontWeight = FontWeight.Bold)
    val currentFind = FindRules.current(findResult, findIndex)
    fun currentIn(effIndex: Int?, text: String): IntRange? =
        if (!activeFind || currentFind == null || effIndex != currentFind.utterance) null
        else FindRules.currentRangeInText(text, findQuery, currentFind.ordinal)
    fun androidx.compose.ui.text.AnnotatedString.Builder.findStyles(len: Int, ranges: List<IntRange>, current: IntRange?) {
        for (r in ranges) if (r.first >= 0 && r.last < len && r.first <= r.last) addStyle(findOther, r.first, r.last + 1)
        if (current != null && current.first >= 0 && current.last < len && current.first <= current.last) {
            addStyle(findCurrent, current.first, current.last + 1)
        }
    }
    fun highlighted(text: String, ranges: List<IntRange>, current: IntRange? = null): androidx.compose.ui.text.AnnotatedString =
        buildAnnotatedString {
            append(text)
            findStyles(text.length, ranges, current)
        }
    if (t.words.isEmpty()) {
        val baseText = eff.firstOrNull()?.text ?: t.text
        val ranges = if (activeFind) findResult.rangesAt(0) else emptyList()
        val prev = FindRules.prevIndex(findIndex, findResult.total)
        val next = FindRules.nextIndex(findIndex, findResult.total)
        Column(Modifier.fillMaxSize()) {
            if (findOpen) FindBar(
                findQuery, onFindQueryChange, findResult.total, findIndex,
                onPrev = { prev?.let { findIndex = it } },
                onNext = { next?.let { findIndex = it } },
                onClose = onFindClose,
                requestFocus = findFocus, onFocusRequested = onFindFocused, onShown = onFindShown,
            )
            Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
                TranscriptViewChips(0, guesses.size, {}, { onGuessMode(true) }, null)
            }
            Box(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                Text(highlighted(baseText, ranges, currentIn(0, baseText)), style = MaterialTheme.typography.bodyLarge)
            }
        }
        return
    }
    val marks by vm.highlights.collectAsState()
    var only by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance?>(null) }
    var editing by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance?>(null) }
    var speakerFor by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance?>(null) }
    var originalFor by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance?>(null) }
    var glossaryFor by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance?>(null) }
    glossaryFor?.let { u ->
        var term by remember(u) { mutableStateOf("") }
        var heard by remember(u) { mutableStateOf("") }
        GtBottomSheet({ glossaryFor = null }, "용어집에 추가") {
            Text(u.text, style = MaterialTheme.typography.bodySmall, maxLines = 4)
            OutlinedTextField(term, { term = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("올바른 표기") })
            OutlinedTextField(heard, { heard = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("잘못 들린 표기 (선택)") })
            Text("이미 전사한 녹음은 그대로입니다. 찾아 바꾸기에서 고칠 수 있습니다.", style = MaterialTheme.typography.bodySmall)
            Button({ vm.addToGlossary(term, heard.ifBlank { null }); glossaryFor = null }, enabled = term.isNotBlank()) { Text("추가") }
        }
    }
    val editRows by vm.edits.collectAsState()
    val originByWs = remember(editRows) { editRows.associate { it.wordStart to it.origin } }
    val utterances = remember(eff, only, marks) { eff.filter { u -> !only || marks.any { it.startMs == u.startMs } } }
    val colors = Gt.colors
    target?.let { u ->
        GtBottomSheet({ target = null }, "발화") {
            // A long utterance must not push the actions off the sheet.
            Text(u.text, maxLines = 4, overflow = TextOverflow.Ellipsis)
            TextButton({ vm.toggleHighlight(u.startMs, u.endMs, u.text); target = null }) {
                Text(if (marks.any { it.startMs == u.startMs }) "하이라이트 해제" else "하이라이트")
            }
            TextButton({ editing = u; target = null }) { Text("수정") }
            TextButton({ speakerFor = u; target = null }) { Text("화자 변경") }
            if (u.edited) {
                TextButton({ originalFor = u; target = null }) { Text("원문 보기") }
                TextButton({ vm.revertEdit(u.wordStart); target = null }) { Text("원래대로") }
            }
            TextButton({ glossaryFor = u; target = null }) { Text("용어집에 추가") }
            TextButton({ copy(u.text); target = null }) { Text("복사") }
            TextButton({ onSeek(u.startMs); target = null }) { Text("여기서부터 재생") }
            TextButton({ ask(u.text); target = null }) { Text("AI에게 질문") }
        }
    }
    editing?.let { u ->
        var text by remember(u) { mutableStateOf(u.text) }
        GtBottomSheet({ editing = null }, "발화 수정 · ${TranscriptFormatter.timestamp(u.startMs)}") {
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 3)
            Text("언제든 원래대로 되돌릴 수 있습니다. 추가 비용은 없습니다.", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ vm.editText(u.wordStart, text); editing = null }) { Text("저장") }
                TextButton({ editing = null }) { Text("취소") }
            }
        }
    }
    originalFor?.let { u ->
        GtBottomSheet({ originalFor = null }, "원문") {
            Text((u.originalSpeaker?.let { SpeakerLabels.display(it, aliases) + ": " } ?: "") + u.originalText)
            TextButton({ vm.revertEdit(u.wordStart); originalFor = null }) { Text("원래대로") }
        }
    }
    speakerFor?.let { u ->
        var all by remember(u) { mutableStateOf(false) }
        val labels = remember(eff) { io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.ids(eff) }
        GtBottomSheet({ speakerFor = null }, "화자 변경") {
            GtListRow("이후 발화도 모두", subtitle = "다음 화자 변경 지점까지") { GtSwitch(all, { all = it }) }
            fun apply(sp: String?) {
                val run = if (all) io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.speakerRun(eff, u.n) else listOf(u)
                vm.setUtteranceSpeaker(run.map { it.wordStart }, sp)
                speakerFor = null
            }
            labels.forEach { sp ->
                GtListRow(SpeakerLabels.display(sp, aliases), onClick = { apply(sp) }, trailing = { if (sp == u.speaker) Text("✓") })
            }
            var next by remember(u, labels) { mutableStateOf<String?>(null) }
            LaunchedEffect(u, labels) { next = vm.newSpeaker(labels) }
            GtListRow("새 화자" + next?.let { " (${SpeakerLabels.names(labels + it, aliases).getValue(it)})" }.orEmpty(), onClick = { next?.let(::apply) })
            if (u.speakerEdited) GtListRow("원래 화자로", onClick = { apply(null) })
        }
    }
    if (polishMode) { PolishedView(eff, aliases, vm, onSeek, guessCount = guesses.size, onGuess = { onPolishMode(false); onGuessMode(true) }) { onPolishMode(false) }; return }
    val speakers = remember(eff) { io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.speakers(eff) }
    val palette = remember(t, speakers) { t.colorsOf(speakers) }
    val separationLine by vm.separationLine.collectAsState()
    val listState = rememberLazyListState()
    val current = utterances.indexOfLast { it.startMs <= positionMs }
    val effIndexByWordStart = remember(eff) { eff.mapIndexed { i, u -> u.wordStart to i }.toMap() }
    fun rangesFor(u: io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance): List<IntRange> =
        if (!activeFind) emptyList() else effIndexByWordStart[u.wordStart]?.let(findResult::rangesAt).orEmpty()
    var pendingFindScroll by remember { mutableStateOf<Int?>(null) }
    fun jumpToFind(hitIndex: Int) {
        findIndex = hitIndex
        val ui = findResult.utteranceAt(hitIndex) ?: return
        val ws = eff.getOrNull(ui)?.wordStart ?: return
        if (only && utterances.none { it.wordStart == ws }) only = false
        pendingFindScroll = ws
    }
    LaunchedEffect(pendingFindScroll, utterances) {
        val ws = pendingFindScroll ?: return@LaunchedEffect
        val at = utterances.indexOfFirst { it.wordStart == ws }
        if (at >= 0) {
            listState.scrollToItem(at + 1)
            pendingFindScroll = null
        }
    }
    LaunchedEffect(jump, only) {
        if (jump != null) {
            if (only) only = false else {
                listState.scrollToItem(utterances.indexOfLast { it.startMs <= jump }.coerceAtLeast(0) + 1)
                consumed()
            }
        }
    }
    LaunchedEffect(current, playing) {
        if (jump == null && playing && current >= 0) listState.animateScrollToItem(current + 1)
    }
    val prevFind = FindRules.prevIndex(findIndex, findResult.total)
    val nextFind = FindRules.nextIndex(findIndex, findResult.total)
    Column(Modifier.fillMaxSize()) {
        if (findOpen) FindBar(
            findQuery, onFindQueryChange, findResult.total, findIndex,
            onPrev = { prevFind?.let(::jumpToFind) },
            onNext = { nextFind?.let(::jumpToFind) },
            onClose = onFindClose,
            requestFocus = findFocus, onFocusRequested = onFindFocused, onShown = onFindShown,
        )
        LazyColumn(state = listState, modifier = Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                TranscriptViewChips(0, guesses.size, {}, { onGuessMode(true) }, { onPolishMode(true) }) {
                    FilterChip(only, { only = !only }, { ChipLabel("하이라이트만 보기") })
                }
                // Who they are is in the header.
                if (speakers.isEmpty()) {
                    val line = separationLine ?: SeparationRules.Line(io.github.stopthinkingman.kirok.network.stt.DiarizeNotes.of(t, durationMs))
                    Text(line.text + " · 발화 메뉴에서 화자를 지정할 수 있습니다", style = MaterialTheme.typography.labelSmall)
                }
                // Also when the user has assigned speakers by hand: the button keeps those.
                separationLine?.let { line ->
                    if (speakers.isNotEmpty()) Text(line.text, style = MaterialTheme.typography.labelSmall)
                    line.action?.let { action -> TextButton({ vm.separate(action) }) { Text(action.label) } }
                }
                SeparateAgainRow(vm, speakers.size, durationMs)
            }
            itemsIndexed(utterances) { _, u ->
                val color = u.speaker?.let { colors.speaker(palette[it] ?: 0) }
                    ?: MaterialTheme.colorScheme.onSurface
                val highlight = MaterialTheme.colorScheme.primaryContainer
                val marked = marks.any { it.startMs == u.startMs }
                val pins = moments.count { it.tMs in u.startMs..u.endMs }
                Column(
                    (if (!marked && !u.edited) Modifier else Modifier.background(if (marked) colors.warningMuted else colors.bgMuted).drawBehind {
                        drawLine(if (marked) colors.warning else colors.accent, Offset.Zero, Offset(0f, size.height), if (u.edited) 3.dp.toPx() else 6.dp.toPx())
                    }.padding(8.dp)),
                ) {
                    Text(
                        (u.speaker?.let { SpeakerLabels.display(it, aliases) } ?: "") + "  " + TranscriptFormatter.timestamp(u.startMs) +
                            (if (pins > 0) "  ⚑$pins" else "") + (if (u.edited) "  " + io.github.stopthinkingman.kirok.data.guess.GuessRules.editTag(if (u.textEdited) originByWs[u.wordStart] else null) else ""),
                        color = color, style = MaterialTheme.typography.labelMedium,
                        modifier = if (u.speaker != null) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier,
                    )
                    val findRanges = rangesFor(u)
                    if (u.textEdited) {
                        // Word timings no longer match the corrected text: the utterance is one block.
                        val active = positionMs in u.startMs..u.endMs
                        Text(
                            highlighted(u.text, findRanges, currentIn(effIndexByWordStart[u.wordStart], u.text)),
                            style = MaterialTheme.typography.bodyLarge.copy(background = if (active) highlight else androidx.compose.ui.graphics.Color.Unspecified),
                            modifier = Modifier.fillMaxWidth().pointerInput(u) {
                                detectTapGestures(onLongPress = { target = u }, onTap = { onSeek(u.startMs) })
                            },
                        )
                    } else {
                        val words = t.words.subList(u.wordStart, u.wordEnd)
                        val starts = IntArray(words.size)
                        val rendered = buildString {
                            words.forEachIndexed { i, w ->
                                if (i > 0) append(' ')
                                starts[i] = length
                                append(w.text.trim())
                            }
                        }
                        val renderedFind = if (activeFind) FindRules.rangesInText(rendered, findQuery) else emptyList()
                        val text = buildAnnotatedString {
                            append(rendered)
                            findStyles(rendered.length, renderedFind, currentIn(effIndexByWordStart[u.wordStart], rendered))
                            words.forEachIndexed { i, w ->
                                if (positionMs in w.startMs..w.endMs) {
                                    val a = starts[i]
                                    val b = a + w.text.trim().length
                                    addStyle(SpanStyle(background = highlight, fontWeight = FontWeight.Bold), a, b)
                                }
                            }
                        }
                        var layout by remember(u) { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
                        Text(text, style = MaterialTheme.typography.bodyLarge, onTextLayout = { layout = it },
                            modifier = Modifier.fillMaxWidth().pointerInput(u) {
                                detectTapGestures(onLongPress = { target = u }, onTap = { point ->
                                    val offset = layout?.getOffsetForPosition(point) ?: 0
                                    onSeek(words[starts.indexOfLast { it <= offset }.coerceAtLeast(0)].startMs)
                                })
                            })
                    }
                }
            }
            item { Spacer(Modifier.height(80.dp)) }
        }
    }
}

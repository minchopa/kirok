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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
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
import io.github.stopthinkingman.kirok.data.model.*
import io.github.stopthinkingman.kirok.ui.detail.ask.AskSheet
import io.github.stopthinkingman.kirok.ui.detail.mindmap.MindmapView
import androidx.compose.material3.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectTapGestures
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
fun DetailScreen(id: Long, settings: AppSettings, onBack: () -> Unit, openSettings: () -> Unit, initialJumpMs: Long? = null, onMap: (Boolean) -> Unit) {
    val vm: DetailViewModel = viewModel(key = "detail-$id", factory = DetailViewModel.factory(LocalContext.current.applicationContext as android.app.Application, id))
    val data by vm.data.collectAsState()
    val rawAliases by vm.aliases.collectAsState()
    val aiSpeakers by vm.aiSpeakers.collectAsState()
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var renameFor by remember { mutableStateOf<String?>(null) }
    var photoView by remember { mutableStateOf<String?>(null) }
    var sheet by remember { mutableStateOf("") }
    var seed by remember { mutableStateOf("") }
    var edited by remember { mutableStateOf<String?>(null) }
    var jump by remember { mutableStateOf<Long?>(null) }
    var momentAt by remember { mutableStateOf(0L) }
    var editingMoment by remember { mutableStateOf<io.github.stopthinkingman.kirok.data.db.MomentEntity?>(null) }
    var calendarFor by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(tab) { onMap(tab == 1) }
    var loaded by remember(id) { mutableStateOf(false) }
    LaunchedEffect(data != null) {
        if (data != null) loaded = true else if (loaded) onBack()
    }
    val d = data ?: run {
        GtScaffold("", navigationIcon = { GtBackButton(onBack) }) { padding ->
            Text("녹음을 불러오는 중이거나 삭제된 녹음입니다.", Modifier.padding(padding).padding(16.dp))
        }
        return
    }
    val r = d.rec
    val title = r.title ?: r.displayName
    val chips by vm.chips.collectAsState()
    val selectedChip by vm.selectedChip.collectAsState()
    val templates by vm.templates.collectAsState()
    val moments by vm.moments.collectAsState()
    val edits by vm.edits.collectAsState()
    val defaults = remember(d.transcript, edits) {
        SpeakerLabels.names(d.transcript?.speakers.orEmpty() + edits.mapNotNull { it.speaker }, emptyMap())
    }
    val aliases = defaults + rawAliases.filterValues { it.isNotBlank() }
    val effective = remember(d.transcript, edits) { d.transcript?.let { io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.build(it, edits) }.orEmpty() }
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
            jumped = true; seek(initialJumpMs); jump = initialJumpMs
            if (DetailUiRules.switchToTranscriptOnJump(timedTranscriptState.value)) tab = 2
        }
        vm.events.collect { e ->
            when (e) {
                is DetailEvent.Message -> android.widget.Toast.makeText(context, e.text, android.widget.Toast.LENGTH_SHORT).show()
                is DetailEvent.JumpTo -> {
                    seek(e.ms); jump = e.ms
                    if (DetailUiRules.switchToTranscriptOnJump(timedTranscriptState.value)) tab = 2
                }
            }
        }
    }
    GtScaffold("", large = false, navigationIcon = { GtBackButton(onBack) }, actions = {
        GtIconButton(if (r.starred) GtIcons.starFilled else GtIcons.star, "고정", { vm.toggleStar() })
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
            Row(Modifier.gtContentWidth().fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(io.github.stopthinkingman.kirok.data.backup.RestoredAudio.MISSING_LABEL, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { linkAudio.launch(arrayOf("audio/*")) }) { Text("파일 연결") }
                if (settings.bridgeConfigured && settings.bridgeCapabilities.backupAudio) TextButton(onClick = vm::fetchAudio) { Text("백업에서 받기") }
            }
        } else GtPlayerBar(positionMs, if (isCurrent) now?.durationMs ?: r.durationMs else r.durationMs, playing, speed, {
            if (isCurrent) playback.toggle(playItem)
            else startPlayback(idlePositionMs.takeIf { it < r.durationMs || r.durationMs <= 0 } ?: 0L)
        }, { if (isCurrent) playback.seekTo(it) else idlePositionMs = it.coerceAtLeast(0) }, {
            if (isCurrent) playback.skip(it) else idlePositionMs = PlaybackRules.skipTarget(idlePositionMs, it, r.durationMs)
        }, {
            speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]
            if (isCurrent) playback.setSpeed(speed)
        }, Modifier.gtContentWidth(), marks = moments.map { it.tMs },
            onMark = { vm.addMoment(positionMs, null) }, onMarkLong = { momentAt = positionMs; sheet = "moment" },
            momentCount = moments.size, onMoments = { sheet = "moments" })
    }, floatingActionButton = {
        if (d.transcript != null && settings.bridgeConfigured && tab != 1)
            ExtendedFloatingActionButton({ ask("") }, containerColor = Gt.colors.accent, contentColor = Gt.colors.onAccent) { Text("✦ AI에게 질문") }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).then(if (tab == 1) Modifier else Modifier.gtContentWidth())) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                if (edited == null) Text(title, Modifier.clickable { edited = title }, style = Gt.type.h2, maxLines = 1)
                else OutlinedTextField(edited.orEmpty(), { edited = it }, singleLine = true, trailingIcon = {
                    GtIconButton(GtIcons.check, "제목 저장", { vm.setTitle(edited.orEmpty()); edited = null })
                })
                if (tab != 1) {
                    Text(listOfNotNull(export.typeLabel, Format.date(Format.recordedMs(r)), Format.duration(r.durationMs)).joinToString(" · "), style = Gt.type.caption)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        val collections by vm.collections.collectAsState()
                        AssistChip({ sheet = "collection" }, { Text("📁 " + (collections.firstOrNull { it.id == r.collectionId }?.name ?: "미분류")) })
                        r.tagList.forEach { tag -> AssistChip({ sheet = "tags" }, { Text("#$tag") }) }
                        TextButton({ sheet = "tags" }) { Text("+ 태그") }
                    }
                    // Two-person call: one tap names the other speaker and remembers the voice.
                    val voiceChip by vm.voiceChip.collectAsState()
                    voiceChip?.let { chip ->
                        AssistChip(
                            { vm.acceptVoiceChip(chip) },
                            { Text("${chip.name} 목소리로 기억하기") },
                            leadingIcon = { GtIcon(GtIcons.recordVoiceOver, null, tint = Gt.colors.textAccent, size = 18.dp) },
                        )
                    }
                }
                GtSegmented(listOf("요약", "마인드맵", "전사문"), tab, { tab = it })
            }
            val wifiWaiting by vm.wifiWaiting.collectAsState()
            d.transcript?.let { Text("전사 엔진 · " + (it.engine ?: "gemini-transcribe-1"), style = MaterialTheme.typography.bodySmall) }
            StatusStrip(settings, d, onRetry = vm::retry, onProcess = vm::process, wifiWaiting = wifiWaiting)
            if (d.transcript != null && !settings.bridgeConfigured)
                TextButton(openSettings) { Text("PC 브리지를 연결하면 질문할 수 있어요") }
            when (tab) {
                0 -> SummaryTab(r.id, summary, r.stateReason, r.userNote, vm, chips, selectedChip, moments, effective,
                    hasTimedTranscript = hasTimedTranscript,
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
                2 -> TranscriptTab(d.transcript, effective, moments, aliases, positionMs, playing, ::seek, { sheet = "speakers" }, vm, ::copy, ::ask, jump) { jump = null }
            }
        }
    }
    when (sheet) {
        "note" -> NoteSheet(r.userNote.orEmpty(), vm, ::close)
        "collection" -> GtBottomSheet(::close, "컬렉션") {
            val collections by vm.collections.collectAsState()
            GtListRow("미분류", onClick = { vm.moveToCollection(null); close() }, trailing = { if (r.collectionId == null) Text("✓") })
            collections.forEach { c -> GtListRow(c.name, onClick = { vm.moveToCollection(c.id); close() }, trailing = { if (r.collectionId == c.id) Text("✓") }) }
            if (collections.isEmpty()) Text("홈의 컬렉션 메뉴에서 만들 수 있어요.", style = MaterialTheme.typography.bodySmall)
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
            Text("선택한 요약을 다시 만들어 마인드맵을 포함합니다. 새 결과가 성공해야 교체되고, PC가 꺼져 있으면 대기로 남습니다.")
            Button({
                val key = selectedChip?.row?.templateKey ?: io.github.stopthinkingman.kirok.data.templates.TemplateKey.of(summary?.type ?: r.summaryTemplate).key
                vm.requestSummary(key, selectedChip?.row?.requestedProvider ?: r.summaryProvider, true); close()
            }) { Text("다시 만들기") }
        }
        "replace" -> FindReplaceSheet(effective, vm, ::close)
        "speakers" -> SpeakerSheet(effective, rawAliases, defaults, aiSpeakers, r.counterpart, vm, ::close)
        "moment" -> MomentSheet(momentAt, vm, ::close)
        "moments" -> MomentsSheet(
            moments, effective, hasTimedTranscript, positionMs,
            onSeek = ::seek,
            onPhoto = { rel -> close(); photoView = rel },
            onEdit = { editingMoment = it; close() },
            onDismiss = ::close,
        )
        "delete" -> GtConfirmDialog("‘$title’을 목록에서 삭제할까요?", "전사문, 요약, 메모와 대화가 삭제됩니다. 원본 파일은 그대로 남으며 자동으로 다시 나타나지 않습니다. 공유로 가져온 사본은 함께 삭제됩니다.", "삭제", { vm.delete(); close() }, ::close)
    }

    photoView?.let { rel -> PhotoViewer(vm.photoFile(rel)) { photoView = null } }
    editingMoment?.let { m -> MomentEditSheet(m, vm) { editingMoment = null } }
    calendarFor?.let { item -> CalendarDraftSheet(item) { calendarFor = null } }
    renameFor?.let { speaker ->
        val speakers = d.transcript?.speakers.orEmpty()
        RenameDialog(
            speaker = speaker,
            current = SpeakerLabels.display(speaker, aliases),
            suggestions = listOfNotNull(d.rec.counterpart, "나"),
            canSwap = speakers.size == 2,
            onSwap = {
                val (a, b) = speakers
                vm.swap(a, b, SpeakerLabels.display(a, aliases), SpeakerLabels.display(b, aliases))
                renameFor = null
            },
            onSave = { vm.rename(speaker, it); renameFor = null },
            onDismiss = { renameFor = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TagSheet(vm: DetailViewModel, tags: List<String>, close: () -> Unit) {
    val all by vm.allTags.collectAsState()
    var input by remember { mutableStateOf("") }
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

@Composable
private fun StatusStrip(settings: AppSettings, d: DetailData, onRetry: () -> Unit, onProcess: () -> Unit, wifiWaiting: Boolean = false) {
    val r = d.rec
    if (r.state == RecordingState.DONE) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StateBadge(r.state)
            io.github.stopthinkingman.kirok.data.budget.WifiWait.displayReason(r.state, r.stateReason, wifiWaiting)
                ?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)) }
        }
        when (r.state) {
            RecordingState.NEEDS_ACTION, RecordingState.RETRYING, RecordingState.SUMMARY_PENDING ->
                TextButton(onClick = onRetry) { Text(if (r.state == RecordingState.SUMMARY_PENDING) "지금 요약" else "다시 시도") }
            RecordingState.SKIPPED, RecordingState.DETECTED -> if (!io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(r.mediaUri)) TextButton(onClick = onProcess) {
                Text("처리하기 (예상 ${settings.costLabel(settings.sttBudget.estimateMicros(r.durationMs))})")
            }
            else -> Unit
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryTab(
    recordingId: Long,
    s: SummaryResult?, reason: String?, note: String?, vm: DetailViewModel,
    chips: List<SummaryChip>, selected: SummaryChip?, moments: List<io.github.stopthinkingman.kirok.data.db.MomentEntity>,
    utterances: List<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance>,
    hasTimedTranscript: Boolean,
    onAdd: () -> Unit, onPhoto: (String) -> Unit, onOpenMoments: () -> Unit, onEditMoment: (io.github.stopthinkingman.kirok.data.db.MomentEntity) -> Unit,
    onCopy: (String) -> Unit, onCalendar: (String) -> Unit,
    edit: () -> Unit,
) {
    var todoMenu by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (chips.isNotEmpty()) {
            val wifiWaiting by vm.wifiWaiting.collectAsState()
            SummaryChipsRow(chips, selected, { vm.selectedSummary.value = it.row.id }, onAdd, vm::setPrimary, vm::regenerate, vm::deleteSummary, wifiWaiting)
            SummaryStaleNotice(selected, moments.size, vm::regenerate)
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
                    Text("직접 작성", style = Gt.type.supporting, modifier = Modifier.weight(1f))
                    Text("메모 $memoCount · 표시 $markCount", style = Gt.type.caption, color = Gt.colors.textSecondary)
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
            Text(reason ?: "아직 요약이 없습니다. 전사문 탭에서 내용을 확인할 수 있습니다.")
            return@Column
        }
        val aiName = selected?.row?.templateName?.takeIf { it.isNotBlank() } ?: s.type.labelKo
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GtIcon(GtIcons.autoAwesome, null, tint = Gt.colors.textAccent, size = 20.dp)
            Column(Modifier.weight(1f)) {
                Text("AI 요약 · $aiName", style = MaterialTheme.typography.titleSmall)
                Text("AI가 만든 내용이라 틀릴 수 있어요", style = Gt.type.caption, color = Gt.colors.textSecondary)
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
        s.sections().forEach { section ->
            SectionCard(section.title) {
                section.items.forEachIndexed { i, item ->
                    val key = io.github.stopthinkingman.kirok.util.Hashing.sha256Hex(section.title + "/" + item)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (section.isTodo) Checkbox(key in checks, { vm.toggleTodo(key) })
                        Text(if (section.isTodo) item else "• $item", Modifier.weight(1f))
                        EvidenceChip(s.evidenceFor(section, i), utterances, vm::jumpTo)
                        if (section.isTodo) Box {
                            GtIconButton(GtIcons.moreVert, "더보기", { todoMenu = key })
                            DropdownMenu(todoMenu == key, { todoMenu = null }) {
                                if (key !in checks) DropdownMenuItem({ Text("일정 만들기") }, { todoMenu = null; onCalendar(item) })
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
    eff: List<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance>,
    moments: List<io.github.stopthinkingman.kirok.data.db.MomentEntity>,
    aliases: Map<String, String>,
    positionMs: Long,
    playing: Boolean,
    onSeek: (Long) -> Unit,
    onSpeakers: () -> Unit,
    vm: DetailViewModel, copy: (String) -> Unit, ask: (String) -> Unit, jump: Long?, consumed: () -> Unit,
) {
    if (t == null) {
        Text("아직 전사문이 없습니다.", Modifier.padding(16.dp)); return
    }
    if (t.words.isEmpty()) {
        Text(eff.firstOrNull()?.text ?: t.text, Modifier.verticalScroll(rememberScrollState()).padding(16.dp)); return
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
            Text("이미 전사한 녹음은 다시 전사하지 않습니다. 찾아 바꾸기에서 추천으로 고칠 수 있어요.", style = MaterialTheme.typography.bodySmall)
            Button({ vm.addToGlossary(term, heard.ifBlank { null }); glossaryFor = null }, enabled = term.isNotBlank()) { Text("추가") }
        }
    }
    val utterances = remember(eff, only, marks) { eff.filter { u -> !only || marks.any { it.startMs == u.startMs } } }
    val colors = Gt.colors
    target?.let { u ->
        GtBottomSheet({ target = null }, "발화") {
            Text(u.text)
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
            Text("원본은 보존되며 언제든 원래대로 되돌릴 수 있습니다. 다시 전사하지 않습니다(추가 비용 없음).", style = MaterialTheme.typography.bodySmall)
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
        val labels = remember(eff) { (eff.mapNotNull { it.originalSpeaker } + eff.mapNotNull { it.speaker }).distinct() }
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
            val next = "speaker_${labels.size + 1}"
            GtListRow("새 화자 (${SpeakerLabels.display(next)})", onClick = { apply(next) })
            if (u.speakerEdited) GtListRow("원래 화자로", onClick = { apply(null) })
        }
    }
    var polishMode by rememberSaveable { mutableStateOf(false) }
    if (polishMode) { PolishedView(eff, aliases, vm, onSeek) { polishMode = false }; return }
    val speakers = remember(eff) { io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.speakers(eff) }
    val listState = rememberLazyListState()
    val current = utterances.indexOfLast { it.startMs <= positionMs }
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
    LazyColumn(state = listState, contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(true, {}, { Text("원문") })
                FilterChip(false, { polishMode = true }, { Text("정리본") })
                FilterChip(only, { only = !only }, { Text("하이라이트만 보기") })
            }
            if (speakers.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                speakers.forEachIndexed { i, sp ->
                    AssistChip(onClick = onSpeakers, label = { Text(SpeakerLabels.display(sp, aliases), color = colors.speaker(i)) })
                }
                AssistChip(onClick = onSpeakers, label = { Text("화자 관리") })
            } else Text(
                (t.diarizeNote ?: "화자 분리 없음 (15분 초과 녹음)") + " · 발화 메뉴에서 화자를 지정할 수 있습니다",
                style = MaterialTheme.typography.labelSmall,
            )
        }
        itemsIndexed(utterances) { _, u ->
            val color = u.speaker?.let { colors.speaker(speakers.indexOf(it).coerceAtLeast(0)) }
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
                        (if (pins > 0) "  ⚑$pins" else "") + (if (u.edited) "  · 수정됨" else ""),
                    color = color, style = MaterialTheme.typography.labelMedium,
                    modifier = if (u.speaker != null) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier,
                )
                if (u.textEdited) {
                    // Word timings no longer match the corrected text: the utterance is one block.
                    val active = positionMs in u.startMs..u.endMs
                    Text(u.text, style = MaterialTheme.typography.bodyLarge.copy(background = if (active) highlight else androidx.compose.ui.graphics.Color.Unspecified),
                        modifier = Modifier.fillMaxWidth().pointerInput(u) {
                            detectTapGestures(onLongPress = { target = u }, onTap = { onSeek(u.startMs) })
                        })
                } else {
                    val words = t.words.subList(u.wordStart, u.wordEnd)
                    val starts = IntArray(words.size)
                    val text = buildAnnotatedString {
                        words.forEachIndexed { i, w ->
                            if (i > 0) append(' ')
                            starts[i] = length
                            val active = positionMs in w.startMs..w.endMs
                            if (active) withStyle(SpanStyle(background = highlight, fontWeight = FontWeight.Bold)) { append(w.text.trim()) }
                            else append(w.text.trim())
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenameDialog(
    speaker: String,
    current: String,
    suggestions: List<String>,
    canSwap: Boolean,
    onSwap: () -> Unit,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${SpeakerLabels.display(speaker)} 이름 바꾸기") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("이름") })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    suggestions.forEach { s -> AssistChip(onClick = { name = s }, label = { Text(s) }) }
                }
                if (canSwap) OutlinedButton(onClick = onSwap) { Text("나/상대가 바뀌었어요 (뒤집기)") }
                Text("비워 두고 저장하면 기본 이름으로 돌아갑니다.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { onSave(name) }) { Text("저장") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}


@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.folders

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.folders.*
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.sources.CutoffPolicy
import io.github.stopthinkingman.kirok.data.sources.SourceOverlap
import io.github.stopthinkingman.kirok.data.sources.SourceRules
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.common.Format
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.worker.IngestCandidate
import io.github.stopthinkingman.kirok.worker.IngestEngine
import io.github.stopthinkingman.kirok.worker.IngestGate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@Composable
fun FoldersScreen(settings: AppSettings, back: () -> Unit, openIndex: (() -> Unit)? = null) {
    val context = LocalContext.current
    val permission = Manifest.permission.READ_MEDIA_AUDIO
    var allowed by remember { mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) }
    val request = rememberLauncherForActivityResult(RequestPermission()) { allowed = it }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    GtScaffold("감지 폴더", navigationIcon = { GtBackButton(back) }) { padding ->
        if (!allowed) GtEmptyState(GtIcons.folder, "오디오 접근 권한이 필요합니다", actionText = "권한 요청",
            onAction = { request.launch(permission) }, modifier = Modifier.padding(padding))
        else PullToRefreshBox(refreshing, {
            scope.launch {
                refreshing = true
                try {
                    context.graph.folderScanner.refresh()
                    context.graph.detector.scan()
                } finally { refreshing = false }
            }
        }, Modifier.padding(padding)) {
            Column(Modifier.gtContentWidth().fillMaxHeight().verticalScroll(rememberScrollState()).padding(16.dp)) {
                if (openIndex != null) GtListGroup {
                    GtListRow("기기 음성 파일 색인", subtitle = "기기에 있는 녹음을 찾아 골라 담습니다 · 조회만으로는 아무것도 처리하지 않습니다",
                        icon = GtIcons.search, chevron = true, onClick = openIndex)
                }
                FolderCards(settings)
            }
        }
    }
}

/** Kept from v2: a two-step confirmation before something that can cost money. */
internal class FolderCostGate {
    private var pending: (() -> Unit)? by mutableStateOf(null)
    val visible get() = pending != null
    fun request(needsConfirmation: Boolean, apply: () -> Unit) {
        if (needsConfirmation) pending = apply else apply()
    }
    fun finish(confirm: Boolean) {
        val action = pending
        pending = null
        if (confirm) action?.invoke()
    }
}

/** Registered folders (watch_sources) + discovered MediaStore folders + "폴더 직접 선택" (V3_PLAUD_PLAN.md §3.1). */
@Composable
fun FolderCards(s: AppSettings) {
    val context = LocalContext.current
    val g = context.graph
    val scanner = g.folderScanner
    val scope = rememberCoroutineScope()
    val scanned by scanner.folders.collectAsState()
    val sources by g.sources.observe().collectAsState(initial = emptyList())
    val templates by g.db.summaryTemplates().observeActive().collectAsState(initial = emptyList())
    val active = sources.filter { it.removedAtMs == null }
    var register by remember { mutableStateOf<RegisterPlanner.Target?>(null) }
    var detail by remember { mutableStateOf<WatchSourceEntity?>(null) }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(scanner) { scanner.refresh() }
    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    val picker = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            val volumes = runCatching { MediaStore.getExternalVolumeNames(context) }.getOrDefault(emptySet())
            register = RegisterPlanner.plan(uri.toString(), uri.authority, docId, volumes)
        }
    }

    Text("등록한 폴더의 기준일 이후 녹음만 넣습니다. 기준일 이전 파일은 목록에도 넣지 않습니다.")
    Spacer(Modifier.height(8.dp))
    val watch = active.filter { !it.isExclude }
    GtListGroup(title = "등록된 폴더", footer = if (watch.any { it.isSaf }) "외부 폴더는 새 녹음 반영까지 최대 15분 걸립니다" else null) {
        if (watch.isEmpty()) GtListRow("등록된 폴더가 없습니다", subtitle = "아래에서 폴더를 선택하세요")
        watch.forEach { src ->
            val where = src.relativePath ?: "외부 폴더"
            val status = buildString {
                append(CutoffPolicy.label(src.cutoffMs))
                append(if (src.autoProcess) " · 자동 처리" else " · 목록에만")
                templateLabel(src.defaultTemplateKey, templates)?.let { append(" · $it") }
                if (!src.enabled) append("\n일시중지됨")
                if (src.lastError != null) append("\n권한 만료 · 다시 연결")
            }
            GtListRow(src.displayName, subtitle = "$where\n$status", icon = if (src.isSaf) GtIcons.folderOpen else GtIcons.folder,
                onClick = { detail = src }) {
                GtSwitch(src.enabled, { on -> scope.launch { g.sources.setEnabled(src.id, on) } })
            }
        }
    }
    val excluded = active.filter { it.isExclude }
    if (excluded.isNotEmpty()) GtListGroup(title = "제외한 하위 폴더") {
        excluded.forEach { x ->
            GtListRow(x.displayName, subtitle = x.relativePath) {
                TextButton({ scope.launch { g.db.watchSources().delete(x.id) } }) { Text("제외 해제") }
            }
        }
    }

    val discovered = remember(scanned, active) {
        FolderScanner.withConfigured(scanned.orEmpty(), AppSettings(watchFolders = emptyList()))
            .filter { f -> active.none { !it.isExclude && it.relativePath.equals(f.path, true) && SourceRules.sameVolume(it.volume, null) } }
    }
    val (recordings, others) = discovered.partition { it.isRecordingFolder }
    @Composable fun group(title: String, items: List<FolderInfo>) {
        GtListGroup(title = title) {
            items.forEach { f ->
                val governing = SourceRules.governingMediaStore(active, f.path, SourceRules.PRIMARY)
                val latest = if (f.latestAddedSec > 0) " · 최근 " + Format.relative(f.latestAddedSec * 1000) else ""
                val sub = f.path + "\n${f.count}개$latest" + if (governing != null) "\n상위 폴더(${governing.displayName})에 포함됨" else ""
                GtListRow(f.name, subtitle = sub, icon = if (f.isRecordingFolder) GtIcons.mic else GtIcons.folder,
                    onClick = { register = RegisterPlanner.forFolder(f.path) }) {
                    GtSwitch(governing != null, { on ->
                        if (on) register = RegisterPlanner.forFolder(f.path)
                        else scope.launch {
                            // Switching off a folder covered by a parent: an EXCLUDE rule (no cost, no confirmation).
                            runCatching {
                                g.db.watchSources().insert(
                                    WatchSourceEntity(
                                        kind = WatchSourceEntity.KIND_MEDIASTORE, mode = WatchSourceEntity.MODE_EXCLUDE,
                                        volume = SourceRules.PRIMARY, relativePath = FolderRules.normalize(f.path),
                                        displayName = f.name, cutoffMs = System.currentTimeMillis(),
                                    ),
                                )
                            }
                            toast("새 감지만 중단합니다. 기존 녹음은 그대로 남습니다.")
                        }
                    })
                }
            }
        }
    }
    if (recordings.isNotEmpty()) group("발견된 녹음 폴더", recordings)
    if (others.isNotEmpty()) {
        TextButton({ expanded = !expanded }) { Text("기타 오디오 폴더 (${others.size}) " + if (expanded) "⌃" else "⌄") }
        if (expanded) group("기타 오디오", others)
    }
    OutlinedButton({ picker.launch(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Recordings")) }) {
        Text("+ 폴더 직접 선택")
    }

    register?.let { t -> RegisterSheet(t, s, templates, onDone = { register = null; toast(it) }, onDismiss = { register = null }) }
    detail?.let { src ->
        val current = sources.firstOrNull { it.id == src.id }
        if (current == null) detail = null
        else SourceDetailSheet(current, s, templates, onDismiss = { detail = null }, onReconnect = { picker.launch(current.treeUri?.let(Uri::parse)) })
    }
}

internal fun templateLabel(key: String?, templates: List<SummaryTemplateEntity>): String? =
    when (val k = TemplateKey.parse(key)) {
        is TemplateKey.Builtin -> k.type.labelKo
        is TemplateKey.Custom -> templates.firstOrNull { it.id == k.id }?.name ?: "삭제된 템플릿"
        null -> null
    }

/** §6.8: recordings from this folder go into this collection (applies to new ones only). */
@Composable
private fun CollectionPicker(id: Long?, onPick: (Long?) -> Unit) {
    val g = LocalContext.current.graph
    val collections by g.organize.collections().collectAsState(initial = emptyList())
    var open by remember { mutableStateOf(false) }
    GtListRow("기본 컬렉션", value = collections.firstOrNull { it.id == id }?.name ?: "미분류", chevron = true, onClick = { open = true })
    if (open) GtBottomSheet({ open = false }, "기본 컬렉션") {
        GtListRow("미분류", onClick = { onPick(null); open = false }, trailing = { if (id == null) Text("✓") })
        collections.forEach { c -> GtListRow(c.name, onClick = { onPick(c.id); open = false }, trailing = { if (id == c.id) Text("✓") }) }
        if (collections.isEmpty()) Text("홈의 컬렉션 메뉴에서 먼저 만들어 주세요.", style = MaterialTheme.typography.bodySmall)
        Text("이 폴더에서 새로 들어오는 녹음에 적용됩니다.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun TemplatePicker(key: String?, templates: List<SummaryTemplateEntity>, onPick: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    GtListRow("기본 요약 템플릿", value = templateLabel(key, templates) ?: "전역 기본", chevron = true, onClick = { open = true })
    if (open) GtBottomSheet({ open = false }, "기본 요약 템플릿") {
        GtListRow("전역 기본", onClick = { onPick(null); open = false }, trailing = { if (key == null) Text("✓") })
        RecordingType.BUILTIN.forEach { t ->
            val k = TemplateKey.of(t).key
            GtListRow(t.labelKo, onClick = { onPick(k); open = false }, trailing = { if (key == k) Text("✓") })
        }
        templates.forEach { t ->
            val k = TemplateKey.Custom(t.id).key
            GtListRow(t.name, subtitle = "내 템플릿", onClick = { onPick(k); open = false }, trailing = { if (key == k) Text("✓") })
        }
    }
}

private val PRESETS = listOf(
    WatchSourceEntity.PRESET_NOW to "지금 이후",
    WatchSourceEntity.PRESET_D7 to "최근 7일",
    WatchSourceEntity.PRESET_D30 to "최근 30일",
    WatchSourceEntity.PRESET_CUSTOM to "날짜 지정",
)

/** Register sheet with the cut-off choice (§3.1, §4.1) and the past cut-off confirmation (§4.5). */
@Composable
private fun RegisterSheet(
    t: RegisterPlanner.Target, s: AppSettings, templates: List<SummaryTemplateEntity>,
    onDone: (String) -> Unit, onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val g = context.graph
    val scope = rememberCoroutineScope()
    var preset by remember { mutableStateOf(WatchSourceEntity.PRESET_NOW) }
    var date by remember { mutableStateOf<LocalDate?>(null) }
    var pickDate by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(true) }
    var recursive by remember { mutableStateOf(true) }
    var template by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<WatchSourceEntity, List<IngestCandidate>>?>(null) }
    var estimate by remember { mutableStateOf<BackfillEstimate?>(null) }

    fun build(now: Long): WatchSourceEntity = WatchSourceEntity(
        kind = t.kind, volume = t.volume, relativePath = t.relativePath, treeUri = t.treeUri.ifBlank { null },
        displayName = t.displayName, recursive = t.kind == WatchSourceEntity.KIND_MEDIASTORE || recursive,
        cutoffMs = CutoffPolicy.forPreset(preset, now, date), cutoffPreset = preset, autoProcess = auto, defaultTemplateKey = template,
    )

    suspend fun save(src: WatchSourceEntity) {
        try {
            src.treeUri?.let { context.contentResolver.takePersistableUriPermission(Uri.parse(it), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            g.sources.register(src)
            onDone("등록했습니다 · ${CutoffPolicy.label(src.cutoffMs)}")
            g.detector.scan()
        } catch (e: SourceOverlap) {
            onDone("이미 등록된 폴더에 포함됩니다 (${e.existing.displayName})")
        } catch (e: Exception) {
            onDone("폴더를 등록하지 못했습니다")
        }
    }

    GtBottomSheet(onDismiss, t.displayName) {
        Text(t.relativePath ?: "외부 폴더 · 주기 스캔(최대 15분)")
        Text("언제부터 넣을까요?")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PRESETS.forEach { (k, label) ->
                GtChip(if (k == WatchSourceEntity.PRESET_CUSTOM && date != null) date.toString() else label, selected = preset == k, onClick = {
                    preset = k
                    if (k == WatchSourceEntity.PRESET_CUSTOM) pickDate = true
                })
            }
        }
        Text(
            when (preset) {
                WatchSourceEntity.PRESET_NOW -> "→ 지금 이후: 이미 있는 파일은 넣지 않습니다"
                WatchSourceEntity.PRESET_CUSTOM -> if (date == null) "날짜를 고르세요" else "→ $date 00:00 이후 파일 (과거면 건수·비용 확인)"
                else -> "→ 과거 기준일: 등록 전에 대상 건수와 예상 비용을 확인합니다"
            },
            style = MaterialTheme.typography.bodySmall,
        )
        GtListRow("자동 처리", subtitle = if (auto) "새 녹음을 자동으로 전사·요약" else "목록에만 넣고 미처리로 둡니다") { GtSwitch(auto, { auto = it }) }
        TemplatePicker(template, templates) { template = it }
        if (t.kind == WatchSourceEntity.KIND_SAF) GtListRow("하위 폴더 포함") { GtSwitch(recursive, { recursive = it }) }
        GtButton("등록", enabled = !busy && !(preset == WatchSourceEntity.PRESET_CUSTOM && date == null), loading = busy, onClick = {
            scope.launch {
                busy = true
                try {
                    val now = System.currentTimeMillis()
                    val src = build(now)
                    if (CutoffPolicy.isPast(src.cutoffMs, now)) {
                        // §4.5: count/duration/cost from a metadata-only dry run, before anything is stored (I4).
                        src.treeUri?.let { runCatching { context.contentResolver.takePersistableUriPermission(Uri.parse(it), Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
                        val files = g.detector.dryRun(src)
                        val spent = g.recordings.spentThisMonth()
                        estimate = BackfillEstimate.of(files, s.monthlyBudgetMicros, spent, s.sttBudget)
                        confirm = src to files
                    } else save(src)
                } finally { busy = false }
            }
        }, modifier = Modifier.fillMaxWidth())
    }

    if (pickDate) {
        val state = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton({
                    state.selectedDateMillis?.let { date = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
                    pickDate = false
                }) { Text("확인") }
            },
            dismissButton = { TextButton({ pickDate = false }) { Text("취소") } },
        ) { DatePicker(state) }
    }

    confirm?.let { (src, files) ->
        val est = estimate ?: return@let
        GtBottomSheet({ confirm = null }, "이 폴더의 ${CutoffPolicy.label(src.cutoffMs)} 녹음을 넣습니다") {
            Text("대상 ${est.count}개 · 총 ${Format.totalDuration(est.knownMs)}" + if (est.unknownDuration > 0) " · 길이 확인 필요 ${est.unknownDuration}개" else "")
            Text(
                if (est.unknownDuration > 0) "예상 전사 비용: 확인 후 표시 · 이번 달 남은 예산 ${Money.format(est.remainingMicros)}"
                else "예상 전사 비용 ${s.costLabel(est.costMicros)} · 이번 달 남은 예산 ${Money.format(est.remainingMicros)}",
            )
            est.blockReason?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            val approved = IngestEngine.encodeApproved(files.map { it.uri })
            val now = System.currentTimeMillis()
            GtButton("${est.count}개 넣고 자동 처리", enabled = est.autoAllowed && src.autoProcess, onClick = {
                scope.launch { save(src.copy(cutoffConfirmedAtMs = now, approvedUrisJson = approved)); confirm = null }
            }, modifier = Modifier.fillMaxWidth())
            GtButton("목록에만 넣기", variant = ButtonVariant.Secondary, onClick = {
                scope.launch { save(src.copy(cutoffConfirmedAtMs = now, approvedUrisJson = approved, approvedListOnly = true)); confirm = null }
            }, modifier = Modifier.fillMaxWidth())
            TextButton({ confirm = null }) { Text("취소") }
        }
    }
}

/** Card detail: per-folder settings, "넣지 않은 파일 N개 보기", 등록 해제 (§3.1). */
@Composable
private fun SourceDetailSheet(
    src: WatchSourceEntity, s: AppSettings, templates: List<SummaryTemplateEntity>,
    onDismiss: () -> Unit, onReconnect: () -> Unit,
) {
    val context = LocalContext.current
    val g = context.graph
    val scope = rememberCoroutineScope()
    var blocked by remember { mutableStateOf<List<Pair<IngestCandidate, IngestGate.BlockReason>>?>(null) }
    var showBlocked by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    LaunchedEffect(src.id) { blocked = runCatching { g.detector.blockedFiles(src) }.getOrNull() }
    GtBottomSheet(onDismiss, src.displayName) {
        Text((src.relativePath ?: "외부 폴더") + "\n" + CutoffPolicy.label(src.cutoffMs))
        if (src.lastError != null && src.treeUri != null) GtBanner("폴더 권한이 만료됐습니다", actionText = "다시 연결", onAction = onReconnect)
        GtListRow("감지", subtitle = if (src.enabled) "켜짐" else "일시중지 (등록 유지)") {
            GtSwitch(src.enabled, { on -> scope.launch { g.sources.setEnabled(src.id, on) } })
        }
        GtListRow("자동 처리") { GtSwitch(src.autoProcess, { on -> scope.launch { g.sources.update(src.copy(autoProcess = on)) } }) }
        TemplatePicker(src.defaultTemplateKey, templates) { k -> scope.launch { g.sources.update(src.copy(defaultTemplateKey = k)) } }
        CollectionPicker(src.defaultCollectionId) { c -> scope.launch { g.sources.update(src.copy(defaultCollectionId = c)) } }
        val rule = io.github.stopthinkingman.kirok.data.summaries.AutoRules.decode(src.extraTemplateKeys)
        io.github.stopthinkingman.kirok.ui.templates.AutoRuleEditor("자동으로 만들 요약", rule, io.github.stopthinkingman.kirok.data.summaries.AutoRules.MAX_FOLDER_EXTRA, templates, s.bridgeCapabilities) { keys ->
            val enc = io.github.stopthinkingman.kirok.data.summaries.AutoRules.encode(keys, io.github.stopthinkingman.kirok.data.summaries.AutoRules.MAX_FOLDER_EXTRA, rule, System.currentTimeMillis())
            scope.launch { g.sources.update(src.copy(extraTemplateKeys = enc)) }
        }
        if (src.isSaf) GtListRow("하위 폴더 포함") { GtSwitch(src.recursive, { on -> scope.launch { g.sources.update(src.copy(recursive = on)) } }) }
        if (CutoffPolicy.isPast(src.cutoffMs, System.currentTimeMillis())) {
            TextButton({ scope.launch { g.sources.update(src.copy(cutoffMs = System.currentTimeMillis(), cutoffPreset = WatchSourceEntity.PRESET_NOW)) } }) {
                Text("기준일을 지금으로 옮기기")
            }
        }
        val n = blocked?.size
        TextButton({ showBlocked = true }, enabled = (n ?: 0) > 0) {
            Text(if (n == null) "넣지 않은 파일 확인 중…" else "넣지 않은 파일 ${n}개 보기")
        }
        TextButton({ confirmRemove = true }) { Text("등록 해제", color = MaterialTheme.colorScheme.error) }
    }
    if (confirmRemove) GtConfirmDialog(
        "폴더 등록 해제", "새 감지를 멈추고 등록을 해제합니다. 이미 들어온 녹음은 그대로 남습니다.", "해제",
        onConfirm = { confirmRemove = false; scope.launch { g.sources.remove(src.id); onDismiss() } },
        onDismiss = { confirmRemove = false },
    )
    if (showBlocked) blocked?.let { list -> BlockedFilesSheet(list, s, onDismiss = { showBlocked = false }) }
}

/** Files the cut-off keeps out, listed live; selected ones are imported after the I6 cost confirmation. */
@Composable
private fun BlockedFilesSheet(list: List<Pair<IngestCandidate, IngestGate.BlockReason>>, s: AppSettings, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val g = context.graph
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf(setOf<String>()) }
    var confirm by remember { mutableStateOf(false) }
    GtBottomSheet(onDismiss, "넣지 않은 파일 ${list.size}개") {
        list.forEach { (c, reason) ->
            val time = c.dateAddedMs ?: c.modifiedMs
            GtListRow(
                c.displayName,
                subtitle = listOfNotNull(time?.let { Format.date(it) }, c.durationMs.takeIf { it > 0 }?.let { Format.duration(it) }, reason.labelKo).joinToString(" · "),
                onClick = { picked = if (c.uri in picked) picked - c.uri else picked + c.uri },
                trailing = { Checkbox(c.uri in picked, { on -> picked = if (on) picked + c.uri else picked - c.uri }, Modifier.namedByRow()) },
            )
        }
        GtButton("선택한 ${picked.size}개 가져오기", enabled = picked.isNotEmpty(), onClick = { confirm = true }, modifier = Modifier.fillMaxWidth())
    }
    if (confirm) {
        val chosen = list.map { it.first }.filter { it.uri in picked }
        // v3.1: the real month-to-date spend (was 0, which over-stated the remaining budget).
        val spent by g.recordings.observeSpentThisMonth().collectAsState(initial = 0L)
        val est = BackfillEstimate.of(chosen, s.monthlyBudgetMicros, spent, s.sttBudget)
        GtConfirmDialog(
            "선택한 ${chosen.size}개 전사",
            "총 ${Format.totalDuration(est.knownMs)}" + (if (est.unknownDuration > 0) " (길이 미확인 ${est.unknownDuration}개)" else "") +
                " · 예상 전사 비용 ${s.costLabel(est.costMicros)}. 바로 전사 대기열에 넣습니다.",
            "가져오기",
            destructive = false, icon = GtIcons.download,
            onConfirm = {
                confirm = false
                scope.launch {
                    chosen.forEach { runCatching { g.detector.import(Uri.parse(it.uri)) } }
                    Toast.makeText(context, "${chosen.size}개를 가져왔습니다", Toast.LENGTH_SHORT).show()
                    onDismiss()
                }
            },
            onDismiss = { confirm = false },
        )
    }
}

package io.github.stopthinkingman.kirok.ui.home

import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.util.NetworkGate
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.awaitsManualProcessing
import io.github.stopthinkingman.kirok.data.db.tagList
import io.github.stopthinkingman.kirok.data.export.ExportFormatter
import io.github.stopthinkingman.kirok.data.export.ExportInput
import io.github.stopthinkingman.kirok.data.export.ExportOptions
import io.github.stopthinkingman.kirok.data.export.ExportScope
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.common.Format
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import io.github.stopthinkingman.kirok.data.organize.CollectionFilter
import io.github.stopthinkingman.kirok.data.organize.RecordingSort
import kotlinx.coroutines.flow.stateIn
import io.github.stopthinkingman.kirok.worker.BulkCap
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

enum class BridgeIndicator { NOT_CONFIGURED, CHECKING, ONLINE, OFFLINE }

sealed interface HomeFilter {
    data object All : HomeFilter
    data object Starred : HomeFilter
    data class Type(val type: RecordingType) : HomeFilter
    data class Tag(val tag: String) : HomeFilter
}

data class DateGroup(val label: String, val items: List<RecordingEntity>)

data class HomeLists(
    val pinned: List<RecordingEntity> = emptyList(),
    val active: List<RecordingEntity> = emptyList(),
    val groups: List<DateGroup> = emptyList(),
    val skipped: List<RecordingEntity> = emptyList(),
) {
    val isEmpty: Boolean get() = pinned.isEmpty() && active.isEmpty() && groups.isEmpty() && skipped.isEmpty()
    val all: List<RecordingEntity> get() = pinned + active + groups.flatMap { it.items } + skipped
}

sealed interface HomeEvent {
    data class Message(val text: String) : HomeEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app.graph
    private val json = Json { ignoreUnknownKeys = true }
    val query = MutableStateFlow("")
    val filter = MutableStateFlow<HomeFilter>(HomeFilter.All)
    val bridge = MutableStateFlow(BridgeIndicator.NOT_CONFIGURED)
    val refreshing = MutableStateFlow(false)
    val selection = MutableStateFlow<Set<Long>>(emptySet())
    private val _events = MutableSharedFlow<HomeEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<HomeEvent> = _events

    private val source = query.flatMapLatest { q -> if (q.isBlank()) g.recordings.observeAll() else g.recordings.search(q) }

    /** §6.8: collection filter + sort (sort is remembered in DataStore). */
    val collection = MutableStateFlow<CollectionFilter>(CollectionFilter.All)
    val sort: StateFlow<RecordingSort> = g.settings.settings
        .map { RecordingSort.of(it.homeSort) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RecordingSort.NEWEST)
    val collections = g.organize.collections().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val lists: StateFlow<HomeLists> = combine(source, filter, collection, sort) { all, f, c, s -> group(all.filter(c::matches), f, s) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeLists())

    fun setSort(s: RecordingSort) = viewModelScope.launch { g.settings.setHomeSort(s.name) }
    fun createCollection(name: String, moveIds: Collection<Long> = emptyList()) = viewModelScope.launch {
        val id = g.organize.createCollection(name) ?: return@launch
        if (moveIds.isNotEmpty()) { g.organize.move(moveIds, id); clearSelection() }
        _events.tryEmit(HomeEvent.Message("'${name.trim()}' 컬렉션을 만들었습니다"))
    }
    fun renameCollection(id: Long, name: String) = viewModelScope.launch { g.organize.renameCollection(id, name) }
    fun deleteCollection(id: Long) = viewModelScope.launch {
        g.organize.deleteCollection(id)
        if (collection.value == CollectionFilter.Of(id)) collection.value = CollectionFilter.All
        _events.tryEmit(HomeEvent.Message("컬렉션을 삭제했습니다 · 녹음은 미분류로 남습니다"))
    }
    fun moveTo(ids: Collection<Long>, collectionId: Long?) = viewModelScope.launch {
        g.organize.move(ids, collectionId)
        clearSelection()
        _events.tryEmit(HomeEvent.Message("${ids.size}개를 옮겼습니다"))
    }

    val tags: StateFlow<List<String>> = g.recordings.observeAllTags()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** v3.1 §1.6: current network (Wi-Fi rule of [io.github.stopthinkingman.kirok.util.NetworkGate]) held as state. */
    val meteredNow: StateFlow<Boolean> = NetworkGate.observeMetered(app)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** True while Wi-Fi only is on and the phone is on mobile data (the only time anything shows "Wi‑Fi 대기"). */
    val wifiWaiting: StateFlow<Boolean> = combine(g.settings.settings, meteredNow) { s, m -> WifiWait.showsWaiting(s.wifiOnly, m) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Home "Wi‑Fi 대기 중 N개" (0 → hidden). */
    val wifiWaitCount: StateFlow<Int> = combine(wifiWaiting, g.recordings.observeAll()) { w, rows ->
        if (w) WifiWait.waitingCount(rows) else 0
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Snackbar after a manual request that will wait for Wi-Fi (§1.6). */
    private fun wifiNotice(): String? = if (wifiWaiting.value) WifiWait.QUEUED_SNACK else null

    val spentMicros: StateFlow<Long> = g.recordings.observeSpentThisMonth()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    private fun group(all: List<RecordingEntity>, f: HomeFilter, sort: RecordingSort): HomeLists {
        val filtered = when (f) {
            HomeFilter.All -> all
            HomeFilter.Starred -> all.filter { it.starred }
            is HomeFilter.Type -> all.filter { Format.effectiveType(it) == f.type }
            is HomeFilter.Tag -> all.filter { f.tag in it.tagList }
        }
        val pinned = filtered.filter { it.starred }.sortedByDescending { it.starredAtMs ?: 0 }
        val rest = filtered.filterNot { it.starred }
        val active = rest.filter { it.state != RecordingState.DONE && !it.awaitsManualProcessing }
            .sortedWith(compareBy({ rank(it.state) }, { -it.dateAddedSec }))
        val now = System.currentTimeMillis()
        val done = rest.filter { it.state == RecordingState.DONE }.sortedWith(sort.comparator(Format::recordedMs))
        val groups = if (sort.dateGroups) done.groupBy { Format.dateGroup(Format.recordedMs(it), now) }.map { (k, v) -> DateGroup(k, v) }
        else if (done.isEmpty()) emptyList() else listOf(DateGroup(sort.labelKo, done))
        return HomeLists(pinned, active, groups, rest.filter { it.awaitsManualProcessing })
    }

    private fun rank(s: RecordingState) = when (s) {
        RecordingState.NEEDS_ACTION -> 0
        RecordingState.UPLOADING, RecordingState.TRANSCRIBING, RecordingState.SUMMARIZING -> 1
        else -> 2
    }

    /** Layer 3 of detection + summary retry on app open. */
    fun onAppOpened() {
        val ctx = getApplication<Application>()
        WorkScheduler.scanNow(ctx)
        WorkScheduler.enqueueSummarizePending(ctx)
        checkBridge()
    }

    fun checkBridge() = viewModelScope.launch {
        val s = g.settings.current()
        if (!s.bridgeConfigured) { bridge.value = BridgeIndicator.NOT_CONFIGURED; return@launch }
        bridge.value = BridgeIndicator.CHECKING
        val h = runCatching { g.bridgeProbe(s.bridgeUrl, s.bridgeToken).health() }.getOrNull()
        bridge.value = if (h != null) BridgeIndicator.ONLINE else BridgeIndicator.OFFLINE
        // Cache what this bridge can do so offline UI doesn't flicker (§6.3).
        if (h != null && h.capabilities != s.bridgeCapabilities) g.settings.setBridgeCapabilities(s, h.capabilities)
    }

    /** Pull to refresh: the single "scan now" entry point. */
    fun refresh() = viewModelScope.launch {
        refreshing.value = true
        val r = runCatching { g.detector.scan() }.getOrNull()
        WorkScheduler.enqueueSummarizePending(getApplication())
        checkBridge()
        refreshing.value = false
        _events.tryEmit(
            HomeEvent.Message(
                when {
                    r == null -> "스캔 실패 · 오디오 권한을 확인해 주세요"
                    r.queued == 0 && r.skipped == 0 -> "새 녹음이 없어요"
                    else -> "새 녹음 ${r.queued}개 처리 시작" + if (r.skipped > 0) " · ${r.skipped}개 미처리" else ""
                },
            ),
        )
    }

    /** Picker results waiting for the I6 confirmation sheet. */
    val pendingImport = MutableStateFlow<io.github.stopthinkingman.kirok.data.imports.ImportBatch?>(null)

    fun stagePicked(uris: List<Uri>) = viewModelScope.launch {
        val batch = runCatching { g.imports.stagePicked(uris) }.getOrNull()
        if (batch == null || batch.items.isEmpty()) {
            _events.tryEmit(HomeEvent.Message(batch?.rejected?.firstOrNull()?.let { "${it.first}: ${it.second.ko}" } ?: "가져올 수 있는 파일이 없어요"))
        } else pendingImport.value = batch
    }

    fun commitImport(queue: Boolean, template: io.github.stopthinkingman.kirok.data.model.RecordingType) = viewModelScope.launch {
        val batch = pendingImport.value ?: return@launch
        pendingImport.value = null
        val chosen = batch.items.filter { it.existingId == null || (queue && it.existingDeleted) }
        val ok = chosen.count { runCatching { g.detector.importItem(it, queue, template, enqueue = false) }.isSuccess }
        if (queue && ok > 0) WorkScheduler.enqueueTranscribe(getApplication())
        runCatching { g.imports.discard(io.github.stopthinkingman.kirok.data.imports.ImportBatch(batch.items.filter { it !in chosen && it.existingId != null }, emptyList())) }
        _events.tryEmit(
            HomeEvent.Message(
                when {
                    ok < chosen.size -> "${chosen.size - ok}개를 가져오지 못했어요"
                    queue -> "${ok}개 전사를 시작합니다" + (wifiNotice()?.let { " · $it" } ?: "")
                    else -> "${ok}개를 목록에 추가했습니다"
                },
            ),
        )
    }

    fun cancelImport() = viewModelScope.launch {
        val batch = pendingImport.value ?: return@launch
        pendingImport.value = null
        g.imports.discard(batch)
    }

    /** I5: rows held because too many files arrived at once (home banner). */
    val bulkHeld: StateFlow<List<RecordingEntity>> = g.db.recordings().observeWithReason(BulkCap.REASON)
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The user saw count/duration/cost in the banner sheet and approved: queue them (explicit, autoEligible=false). */
    fun approveBulk(ids: Collection<Long>) = viewModelScope.launch {
        ids.forEach { id -> g.recordings.transition(id, RecordingState.QUEUED, "한꺼번에 감지된 녹음 · 확인 후 처리") { it.copy(autoEligible = false) } }
        if (ids.isNotEmpty()) WorkScheduler.enqueueTranscribe(getApplication())
        if (ids.isNotEmpty()) wifiNotice()?.let { _events.tryEmit(HomeEvent.Message(it)) }
    }

    fun dismissBulk(ids: Collection<Long>) = viewModelScope.launch {
        ids.forEach { id -> g.recordings.update(id) { it.copy(stateReason = "직접 선택하면 처리합니다") } }
    }

    fun processSkipped(id: Long) = viewModelScope.launch {
        if (io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(g.recordings.get(id)?.mediaUri)) {
            _events.tryEmit(HomeEvent.Message(io.github.stopthinkingman.kirok.data.backup.RestoredAudio.MISSING_REASON)); return@launch
        }
        g.recordings.transition(id, RecordingState.QUEUED, "수동 처리 요청") { it.copy(autoEligible = false) }?.let {
            WorkScheduler.enqueueTranscribe(getApplication())
            wifiNotice()?.let { m -> _events.tryEmit(HomeEvent.Message(m)) }
        }
    }

    /**
     * v3.1 §2.7: "선택한 N개 전사" for list-only / unprocessed rows, after the same length · cost · remaining-budget sheet
     * (I6). Only SKIPPED/DETECTED rows; always explicit (autoEligible = false); each still passes claimUpload (I7).
     */
    fun processSelected(ids: Collection<Long>) = viewModelScope.launch {
        val rows = processable(ids)
        var n = 0
        rows.forEach { r ->
            g.recordings.transition(r.id, RecordingState.QUEUED, "수동 처리 요청") { it.copy(autoEligible = false) }?.let { n++ }
        }
        if (n > 0) WorkScheduler.enqueueTranscribe(getApplication())
        clearSelection()
        _events.tryEmit(HomeEvent.Message("${n}개 전사를 시작합니다" + (wifiNotice()?.let { " · $it" } ?: "")))
    }

    fun processable(ids: Collection<Long>): List<RecordingEntity> =
        lists.value.all.filter {
            it.id in ids && (it.state == RecordingState.SKIPPED || it.state == RecordingState.DETECTED) && !io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(it)
        }

    /** v3.1 §2.2: one automatic metadata-only index on the first home (rows 0, hashes 0, network 0). (calls, voice) */
    val indexOffer = MutableStateFlow<Pair<Int, Int>?>(null)

    fun maybeOfferIndex(permitted: Boolean) = viewModelScope.launch {
        if (!permitted || indexOffer.value != null) return@launch
        val s = g.settings.current()
        if (s.indexOfferShown) return@launch
        val r = runCatching { g.indexer.index() }.getOrNull() ?: return@launch
        val (calls, voice) = io.github.stopthinkingman.kirok.data.index.AudioIndex.offerCount(r.items)
        if (calls + voice == 0) g.settings.setIndexOfferShown() // nothing to offer: no card, ever
        else indexOffer.value = calls to voice
    }

    fun dismissIndexOffer() = viewModelScope.launch {
        indexOffer.value = null
        g.settings.setIndexOfferShown()
    }

    // ---- selection
    fun toggleSelect(id: Long) { selection.value = selection.value.let { if (id in it) it - id else it + id } }
    fun startSelection(id: Long) { selection.value = setOf(id) }
    fun selectAll() { selection.value = lists.value.all.map { it.id }.toSet() }
    fun clearSelection() { selection.value = emptySet() }

    fun toggleStar(ids: Collection<Long>) = viewModelScope.launch {
        val rows = lists.value.all.filter { it.id in ids }
        val makeStarred = rows.any { !it.starred }
        g.recordings.setStarred(ids, makeStarred)
        clearSelection()
    }

    fun deliverSinks(ids: Collection<Long>) = viewModelScope.launch {
        var ok = 0
        var failed: String? = null
        for (id in ids) {
            try {
                if (io.github.stopthinkingman.kirok.data.summaries.SummaryDelivery.deliverOne(g, id) > 0) ok++
            } catch (e: Exception) {
                failed = io.github.stopthinkingman.kirok.data.summaries.SummaryDelivery.errorMessage(e)
            }
        }
        clearSelection()
        _events.tryEmit(HomeEvent.Message(
            when {
                failed != null && ok == 0 -> failed!!
                failed != null -> "${ok}개를 PC에 저장했고 일부는 실패했어요 · $failed"
                ok == 0 -> "PC에 저장할 요약이 없습니다"
                else -> "${ok}개 녹음의 요약을 PC에 다시 저장하도록 요청했습니다"
            },
        ))
    }

    fun delete(ids: Collection<Long>, label: String) = viewModelScope.launch {
        g.deletes.delete(ids, label)
        clearSelection()
    }


    fun inProgressCount(ids: Collection<Long>): Int = lists.value.all.count { it.id in ids && it.state.isInProgress }

    /** Multi-select share: recordings' Markdown summary documents joined. */
    fun shareText(ids: Collection<Long>): String {
        val rows = lists.value.all.filter { it.id in ids }
        return ExportFormatter.markdownMany(rows.map { exportInput(it) }, ExportOptions(scope = ExportScope.SUMMARY))
    }

    private fun exportInput(r: RecordingEntity) = ExportInput(
        title = r.title ?: r.displayName,
        recordedAtMs = Format.recordedMs(r),
        durationMs = r.durationMs,
        typeLabel = Format.effectiveType(r)?.labelKo,
        summary = r.summaryJson?.let { runCatching { json.decodeFromString(SummaryResult.serializer(), it) }.getOrNull() },
        transcript = r.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
            ?: r.transcriptText?.let { Transcript(it) },
        userNote = r.userNote,
        tags = r.tagList,
    )
}

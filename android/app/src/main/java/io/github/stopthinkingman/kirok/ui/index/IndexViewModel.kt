package io.github.stopthinkingman.kirok.ui.index

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.data.imports.ImportBatch
import io.github.stopthinkingman.kirok.data.index.AudioIndex
import io.github.stopthinkingman.kirok.data.index.IndexFilter
import io.github.stopthinkingman.kirok.data.index.IndexImport
import io.github.stopthinkingman.kirok.data.index.IndexedAudio
import io.github.stopthinkingman.kirok.data.index.SavedIndexFilter
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.util.NetworkGate
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * v3.1 §2: the device index lives only here, in memory (N1/N8). Nothing is written until a button of the I6 sheet;
 * the selection goes through [IndexImport] and the existing `importItem` path.
 */
class IndexViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app.graph

    val items = MutableStateFlow<List<IndexedAudio>?>(null)
    val truncated = MutableStateFlow(false)
    val loading = MutableStateFlow(false)
    val filter = MutableStateFlow(IndexFilter())
    val selected = MutableStateFlow<Set<String>>(emptySet())
    /** Preparation progress (done, total); null when idle. */
    val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    /** Prepared batch waiting for the confirmation sheet (전사 시작 path). */
    val staged = MutableStateFlow<IndexImport.Staged?>(null)
    val revive = MutableStateFlow<Set<Long>>(emptySet())
    val bulkAck = MutableStateFlow(false)
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val events: SharedFlow<String> = _events
    private var job: Job? = null
    @Volatile private var cancelRequested = false

    val settings = g.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val spent: StateFlow<Long> = g.recordings.observeSpentThisMonth().stateIn(viewModelScope, SharingStarted.Eagerly, 0L)
    val routeNow: StateFlow<io.github.stopthinkingman.kirok.data.budget.NetworkRoute> = NetworkGate.observeRoute(app).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), io.github.stopthinkingman.kirok.data.budget.NetworkRoute.WIFI)

    /** (recordings, other audio) after the filter. */
    val visible: StateFlow<Pair<List<IndexedAudio>, List<IndexedAudio>>> = combine(items, filter) { list, f ->
        f.apply(list.orEmpty(), System.currentTimeMillis())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList<IndexedAudio>() to emptyList())

    private var filterLoaded = false

    fun load() = viewModelScope.launch {
        if (!filterLoaded) {
            val s = g.settings.current()
            filter.value = SavedIndexFilter.decode(s.indexFilter, s.minDurationSec)
            filterLoaded = true
        }
        loading.value = true
        val r = runCatching { g.indexer.index() }.getOrNull()
        items.value = r?.items.orEmpty()
        truncated.value = r?.truncated == true
        // A file that left the list (or got imported meanwhile) cannot stay selected.
        val alive = r?.items?.filter(AudioIndex::checkable)?.map { it.uri }?.toSet().orEmpty()
        selected.value = selected.value intersect alive
        loading.value = false
    }

    fun setFilter(f: IndexFilter) {
        filter.value = f
        // N8: period, length and kind only.
        viewModelScope.launch { g.settings.setIndexFilter(f.saved()) }
    }

    fun toggle(a: IndexedAudio) {
        if (!AudioIndex.checkable(a)) return
        selected.value = selected.value.let { if (a.uri in it) it - a.uri else it + a.uri }
    }

    fun selectAll() { selected.value = selected.value + AudioIndex.selectAll(visible.value.first) }
    fun clearSelection() { selected.value = emptySet() }

    fun chosen(): List<IndexedAudio> = items.value.orEmpty().filter { it.uri in selected.value }

    private fun prepare(then: suspend (IndexImport.Staged) -> Unit) {
        if (job?.isActive == true) return
        val files = chosen()
        if (!AudioIndex.canTake(files.size)) { _events.tryEmit(AudioIndex.MAX_SELECT_MESSAGE); return }
        cancelRequested = false
        job = viewModelScope.launch {
            progress.value = 0 to files.size
            try {
                val st = g.imports.stageIndexed(files, { d, t -> progress.value = d to t }, { cancelRequested })
                if (st.cancelled) { _events.tryEmit("준비를 취소했습니다 · 아무것도 담지 않았습니다"); return@launch }
                then(st)
            } finally {
                progress.value = null
            }
        }
    }

    fun cancelPrepare() { cancelRequested = true }

    /** "목록에만 담기": new files only, SKIPPED, no cost, no network. */
    fun listOnly() = prepare { st -> commitListOnly(st.batch, st) }

    /** "예상 비용 확인 후 전사 시작": prepare, then the I6 sheet with real numbers. */
    fun prepareStart() = prepare { st ->
        revive.value = emptySet()
        bulkAck.value = false
        if (st.batch.items.isEmpty()) _events.tryEmit(st.batch.rejected.firstOrNull()?.let { "${it.first}: ${it.second.ko}" } ?: "담을 수 있는 파일이 없어요")
        else staged.value = st
    }

    fun toggleRevive(id: Long) { revive.value = revive.value.let { if (id in it) it - id else it + id } }

    fun confirm(): IndexImport.Confirm? {
        val st = staged.value ?: return null
        val s = settings.value ?: return null
        return IndexImport.confirm(st.batch, revive.value, spent.value, s.monthlyBudgetMicros, s.transcribeNotReadyReason == null, bulkAck.value, s.sttBudget, s.transcribeNotReadyReason)
    }

    fun start(template: RecordingType) = viewModelScope.launch {
        val st = staged.value ?: return@launch
        val c = confirm() ?: return@launch
        if (!c.canStart) return@launch
        staged.value = null
        val chosen = IndexImport.toStart(st.batch, revive.value)
        val ok = chosen.count { runCatching { g.detector.importItem(it, queue = true, template = template, enqueue = false) }.isSuccess }
        if (ok > 0) io.github.stopthinkingman.kirok.worker.WorkScheduler.enqueueTranscribe(getApplication()) // one wake-up for the batch
        val wifi = if (WifiWait.showsWaiting(settings.value?.wifiOnly == true, routeNow.value)) " · ${WifiWait.QUEUED_SNACK}" else ""
        _events.tryEmit(if (ok < chosen.size) "${chosen.size - ok}개를 담지 못했어요" else "${ok}개 전사를 시작합니다$wifi")
        selected.value = emptySet()
        load()
    }

    fun listOnlyFromSheet() = viewModelScope.launch {
        val st = staged.value ?: return@launch
        staged.value = null
        commitListOnly(st.batch, st)
    }

    private suspend fun commitListOnly(batch: ImportBatch, st: IndexImport.Staged) {
        val items = IndexImport.listOnly(batch)
        val ok = items.count { runCatching { g.detector.importItem(it, queue = false, template = null) }.isSuccess }
        val skipped = batch.items.size - items.size + st.duplicatesInSelection
        _events.tryEmit(IndexImport.listOnlyMessage(ok, skipped))
        selected.value = emptySet()
        load()
    }

    fun dismissSheet() { staged.value = null }
}

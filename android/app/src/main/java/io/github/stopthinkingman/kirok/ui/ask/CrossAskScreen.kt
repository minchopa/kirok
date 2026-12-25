@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package io.github.stopthinkingman.kirok.ui.ask

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportDomain
import androidx.compose.runtime.saveable.rememberSaveable
import android.app.Application
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.stopthinkingman.kirok.data.ask.CrossAnswerJson
import io.github.stopthinkingman.kirok.data.ask.CrossAsk
import io.github.stopthinkingman.kirok.data.ask.CrossCitation
import io.github.stopthinkingman.kirok.data.ask.CrossScope
import io.github.stopthinkingman.kirok.data.db.AskMessageEntity
import io.github.stopthinkingman.kirok.data.db.AskThreadMessageEntity
import io.github.stopthinkingman.kirok.data.glossary.GlossaryRules
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.AskErrors
import io.github.stopthinkingman.kirok.network.bridge.AskRequest
import io.github.stopthinkingman.kirok.network.bridge.AskTurn
import io.github.stopthinkingman.kirok.ui.components.GtBackButton
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtCard
import io.github.stopthinkingman.kirok.ui.components.GtIconButton
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.components.GtScaffold
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

class CrossAskViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app.graph
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    val scope = MutableStateFlow(CrossScope())
    val threadId = MutableStateFlow<Long?>(null)
    val waiting = MutableStateFlow<String?>(null)
    val error = MutableStateFlow<String?>(null)
    /** v3.1 (review P1): a question refused for Wi-Fi only after it was accepted, to put back into the field. */
    val restore = MutableStateFlow<String?>(null)
    private var job: Job? = null

    val threads = g.crossAsk.observeThreads().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val messages: StateFlow<List<AskThreadMessageEntity>> = threadId.flatMapLatest { id -> id?.let { g.crossAsk.observeMessages(it) } ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val collections = g.db.collections().observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val tags = g.recordings.observeAllTags().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val settings = g.settings.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun parse(m: AskThreadMessageEntity) = g.crossAsk.parse(m)

    fun openThread(id: Long?) {
        threadId.value = id
        if (id != null) viewModelScope.launch {
            g.db.askThreads().thread(id)?.let { t -> runCatching { json.decodeFromString(CrossScope.serializer(), t.scopeJson) }.getOrNull()?.let { scope.value = it } }
        }
    }

    fun deleteThread(id: Long) = viewModelScope.launch { g.crossAsk.deleteThread(id); if (threadId.value == id) threadId.value = null }
    fun noticeShown() = viewModelScope.launch { g.settings.setCrossAskNoticeShown() }

    private suspend fun bridgeAllowedNow() = io.github.stopthinkingman.kirok.data.budget.UploadPolicy.routeAllowedNow(
        wifiOnly = { g.settings.current().wifiOnly },
        route = { io.github.stopthinkingman.kirok.util.NetworkGate.route(getApplication()) },
    )

    /** False: nothing sent and the caller keeps the input (Wi-Fi only on mobile data, v3.1 §1.6). */
    fun ask(question: String, provider: AskProvider): Boolean {
        val q = question.trim().take(AskRequest.MAX_QUESTION)
        if (q.isEmpty() || waiting.value != null) return false
        if (!io.github.stopthinkingman.kirok.data.budget.UploadPolicy.bridgeAllowed(
                io.github.stopthinkingman.kirok.util.NetworkGate.route(getApplication()), settings.value?.wifiOnly == true)) {
            error.value = io.github.stopthinkingman.kirok.data.budget.WifiWait.ASK_BLOCKED
            return false
        }
        job = viewModelScope.launch {
            waiting.value = q
            error.value = null
            try {
                val s = g.settings.current()
                // W2: re-checked with the latest settings right before anything leaves the phone.
                if (!bridgeAllowedNow()) throw IllegalStateException(io.github.stopthinkingman.kirok.data.budget.WifiWait.ASK_BLOCKED)
                if (!s.bridgeCapabilities.askMulti) throw IllegalStateException("PC 브리지(v0.3)로 업데이트하면 여러 녹음에 질문할 수 있어요")
                val sc = scope.value
                val (docs, hits) = g.crossAsk.prepare(q, sc)
                val plan = CrossAsk.plan(q, docs, hits)
                if (plan.sources.isEmpty()) throw IllegalStateException("질문할 수 있는 녹음이 없어요 (전사된 녹음만, 삭제·제외한 녹음은 빠집니다)")
                // Earlier answers built from now deleted/excluded recordings are never re-sent (§6.7).
                val hist = threadId.value?.let { g.crossAsk.history(it, AskRequest.MAX_HISTORY_PAIRS, AskRequest.MAX_HISTORY_TEXT) }
                val history = hist?.turns.orEmpty()
                val glossary = if (s.bridgeCapabilities.glossary) GlossaryRules.forBridge(g.glossary.all(), plan.wire.joinToString("\n") { it.excerpt + it.summary }) else emptyList()
                val req = AskRequest(
                    provider = provider.wire,
                    question = q, transcript = "", history = history, fallbackOrder = emptyList(),
                    sources = plan.wire, glossary = glossary.takeIf { it.isNotEmpty() },
                )
                val r = g.bridgeAsk(s).ask(req)
                // Validation needs utterances of cited recordings; deleted/excluded ones are dropped (§6.7).
                val cache = HashMap<Long, List<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance>>()
                val alive = HashMap<Long, Boolean>()
                for (c in r.citations) {
                    val id = plan.sources.firstOrNull { it.ref == c.ref }?.recordingId ?: continue
                    if (id !in cache) { cache[id] = g.crossAsk.utterances(id); alive[id] = g.crossAsk.alive(id) }
                }
                val cits = CrossAsk.validate(r.citations, plan, { cache[it].orEmpty() }, { alive[it] == true })
                val answer = CrossAnswerJson(cits, r.followUps.take(3))
                val tid = g.crossAsk.save(
                    threadId.value, sc, json.encodeToString(CrossScope.serializer(), sc), q, r.answer, g.crossAsk.encode(answer),
                    r.providerUsed, plan, cits.map { it.recordingId }.toSet(), hist?.inherited.orEmpty(),
                )
                if (tid == null) error.value = "답변 중에 녹음이 삭제되거나 제외되어 답변을 저장하지 않았습니다" else threadId.value = tid
            } catch (e: CancellationException) {
                throw e
            } catch (e: io.github.stopthinkingman.kirok.network.bridge.BridgeException.WifiOnlyHold) {
                error.value = io.github.stopthinkingman.kirok.data.budget.WifiWait.ASK_BLOCKED
                restore.value = q
            } catch (e: IllegalStateException) {
                error.value = e.message
                if (e.message == io.github.stopthinkingman.kirok.data.budget.WifiWait.ASK_BLOCKED) restore.value = q
            } catch (e: Exception) {
                ReportCodes.bridge(e).let { ErrorReporter.report(ReportDomain.ASK, it.code, it.httpStatus, e) }
                error.value = AskErrors.messageKo(e)
            } finally {
                waiting.value = null
            }
        }
        return true
    }

    fun cancel() { job?.cancel(); job = null; waiting.value = null }
}

/** 전체 녹음에 질문 (§6.7). [preselected] = home multi-select "질문". */
@Composable
fun CrossAskScreen(preselected: List<Long>, back: () -> Unit, openRecording: (Long, Long?) -> Unit, vm: CrossAskViewModel = viewModel()) {
    val scope by vm.scope.collectAsState()
    val threadId by vm.threadId.collectAsState()
    val threads by vm.threads.collectAsState()
    val messages by vm.messages.collectAsState()
    val waiting by vm.waiting.collectAsState()
    val error by vm.error.collectAsState()
    val collections by vm.collections.collectAsState()
    val tags by vm.tags.collectAsState()
    val settings by vm.settings.collectAsState()
    var provider by rememberSaveable { mutableStateOf(AskProvider.AUTO) }
    var input by remember { mutableStateOf("") }
    val restore by vm.restore.collectAsState()
    LaunchedEffect(restore) { restore?.let { if (input.isBlank()) input = it; vm.restore.value = null } }
    var history by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf("") }
    LaunchedEffect(preselected) { if (preselected.isNotEmpty()) vm.scope.value = CrossScope(CrossScope.SELECTED, ids = preselected) }
    val showNotice = settings?.let { !it.crossAskNoticeShown } == true
    GtScaffold("전체 녹음에 질문", large = false, navigationIcon = { GtBackButton(back) }, actions = {
        GtIconButton(GtIcons.history, "지난 질문", { history = true })
        GtIconButton(GtIcons.add, "새 대화", { vm.openThread(null) })
    }, bottomBar = {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(12.dp)) {
            if (waiting != null) Row(verticalAlignment = Alignment.CenterVertically) {
                LinearProgressIndicator(Modifier.weight(1f))
                TextButton(vm::cancel) { Text("취소") }
            }
            // Beside the button a narrow window leaves the question a few letters: the button goes below then.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val question: @Composable (Modifier) -> Unit = { m ->
                    OutlinedTextField(input, { input = it.take(AskRequest.MAX_QUESTION) }, m, placeholder = { Text("예: 지난달 A사와 합의한 납기가 언제였지?") }, maxLines = 4)
                }
                val send: @Composable () -> Unit = {
                    TextButton({ if (vm.ask(input, provider)) input = "" }, enabled = input.isNotBlank() && waiting == null && settings?.bridgeConfigured == true) { Text("질문") }
                }
                if (maxWidth < 300.dp) Column(horizontalAlignment = Alignment.End) { question(Modifier.fillMaxWidth()); send() }
                else Row(verticalAlignment = Alignment.CenterVertically) { question(Modifier.weight(1f)); send() }
            }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).gtContentWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { AskProviderChips(provider) { provider = it } }
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(scope.kind == CrossScope.ALL, { vm.scope.value = CrossScope() }, { Text("전체") })
                    FilterChip(scope.kind == CrossScope.COLLECTION, { picker = "collection" },
                        { Text("컬렉션" + (collections.firstOrNull { it.id == scope.collectionId }?.let { ": ${it.name}" } ?: "")) })
                    FilterChip(scope.kind == CrossScope.TAG, { picker = "tag" }, { Text(scope.tag?.takeIf { scope.kind == CrossScope.TAG }?.let { "#$it" } ?: "태그") })
                    FilterChip(scope.kind == CrossScope.RECENT, { vm.scope.value = CrossScope(CrossScope.RECENT, days = 30) }, { Text("최근 30일") })
                    if (preselected.isNotEmpty()) FilterChip(scope.kind == CrossScope.SELECTED, { vm.scope.value = CrossScope(CrossScope.SELECTED, ids = preselected) }, { Text("선택한 ${preselected.size}개") })
                }
                if (settings?.bridgeConfigured != true) Text("PC 브리지를 연결하면 질문할 수 있어요.", color = Gt.colors.textRed)
                else if (settings?.bridgeCapabilities?.askMulti != true) Text("연결된 PC 브리지가 여러 녹음 질문을 지원하지 않습니다(v0.3 필요).", color = Gt.colors.textRed)
            }
            if (showNotice) item {
                GtCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("질문과 관련된 녹음 일부(발췌)와 요약이 PC 브리지로 전송됩니다. 삭제했거나 '전체 질문에서 제외'한 녹음은 보내지 않습니다.")
                        TextButton(vm::noticeShown) { Text("확인") }
                    }
                }
            }
            items(messages, key = { it.id }) { m ->
                if (m.role == AskMessageEntity.ROLE_USER) {
                    Text("Q. ${m.text}", style = MaterialTheme.typography.titleSmall)
                } else {
                    val a = remember(m) { vm.parse(m) }
                    GtCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(m.text)
                            a.citations.forEach { c -> CitationChip(c) { openRecording(c.recordingId, c.ms) } }
                            if (a.followUps.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                a.followUps.forEach { f -> AssistChip({ input = f }, { Text(f) }) }
                            }
                        }
                    }
                }
            }
            waiting?.let { q -> item { Text("Q. $q", style = MaterialTheme.typography.titleSmall); Text("녹음을 찾고 답을 만드는 중…", style = MaterialTheme.typography.bodySmall) } }
            error?.let { e -> item { Text(e, color = Gt.colors.textRed) } }
            if (messages.isEmpty() && waiting == null) item {
                Text("여러 녹음에 걸친 질문을 할 수 있어요. 기기에서 관련 녹음을 먼저 추린 뒤 발췌만 보내며, 답의 인용을 누르면 그 녹음의 해당 부분으로 이동합니다.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (history) GtBottomSheet({ history = false }, "지난 질문") {
        if (threads.isEmpty()) Text("아직 대화가 없어요.")
        threads.forEach { t ->
            GtListRow(t.title, subtitle = io.github.stopthinkingman.kirok.ui.common.Format.relative(t.updatedAtMs), onClick = { vm.openThread(t.id); history = false },
                trailing = { TextButton({ vm.deleteThread(t.id) }) { Text("삭제") } })
        }
    }
    when (picker) {
        "collection" -> GtBottomSheet({ picker = "" }, "컬렉션") {
            if (collections.isEmpty()) Text("컬렉션이 없어요. 홈에서 만들 수 있습니다.")
            collections.forEach { c -> GtListRow(c.name, onClick = { vm.scope.value = CrossScope(CrossScope.COLLECTION, collectionId = c.id); picker = "" }) }
        }
        "tag" -> GtBottomSheet({ picker = "" }, "태그") {
            if (tags.isEmpty()) Text("태그가 없어요.")
            tags.forEach { t -> GtListRow("#$t", onClick = { vm.scope.value = CrossScope(CrossScope.TAG, tag = t); picker = "" }) }
        }
    }
}

@Composable
private fun CitationChip(c: CrossCitation, onClick: () -> Unit) {
    AssistChip(onClick, {
        Text(
            "[${c.title}" + (if (c.label.isNotEmpty()) " · ${c.label}" else "") + "] " + c.quote.take(60),
            style = MaterialTheme.typography.bodySmall, maxLines = 2,
        )
    })
}

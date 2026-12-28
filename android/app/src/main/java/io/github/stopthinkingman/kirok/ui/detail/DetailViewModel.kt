package io.github.stopthinkingman.kirok.ui.detail

import io.github.stopthinkingman.kirok.data.library.EditsOnScreen
import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportDomain
import io.github.stopthinkingman.kirok.ui.ask.AskProvider
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.util.NetworkGate
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.stopthinkingman.kirok.data.db.AskMessageEntity
import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner
import io.github.stopthinkingman.kirok.data.summaries.TooManySummaries
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import io.github.stopthinkingman.kirok.data.guess.TermSuggestRules
import io.github.stopthinkingman.kirok.data.moments.TooManyPhotos
import io.github.stopthinkingman.kirok.data.db.HighlightEntity
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.AskCitation
import io.github.stopthinkingman.kirok.network.bridge.AskErrors
import io.github.stopthinkingman.kirok.network.bridge.AskMeta
import io.github.stopthinkingman.kirok.network.bridge.AskRequest
import io.github.stopthinkingman.kirok.ui.common.Format
import io.github.stopthinkingman.kirok.ui.detail.ask.AskLogic
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.time.Instant

/** A summary chip (§6.1): its row, parsed result and staleness flags. */
data class SummaryChip(
    val row: SummaryEntity,
    val result: SummaryResult?,
    val transcriptStale: Boolean,
    val notesStale: Boolean,
)

sealed interface AskState {
    data object Idle : AskState
    data class Waiting(val question: String, val startedAtMs: Long) : AskState
    data class Failed(val question: String, val message: String) : AskState
}

sealed interface DetailEvent {
    data class Message(val text: String) : DetailEvent
    /** Seek the player and show the transcript at that time (citation / mind map / highlight). */
    data class JumpTo(val ms: Long) : DetailEvent
    /** M2: a newly shown "단어 등록 추천" pair; the snackbar offers [등록]. */
    data class SuggestTerm(val id: Long, val misheard: String, val term: String) : DetailEvent
}

class DetailViewModel(app: Application, val id: Long) : AndroidViewModel(app) {
    private val g = app.graph
    private val json = Json { ignoreUnknownKeys = true }
    private val _events = MutableSharedFlow<DetailEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<DetailEvent> = _events

    init {
        // Safety net: opening a recording refreshes its derived searchExtra (legacy rows / missed write hooks).
        viewModelScope.launch { runCatching { g.searchIndexer.refresh(id) } }
        // M2 추측 보정: opening the recording, and every glossary change while it is open, refreshes its glossary
        // guesses (diff-based and idempotent, so an unchanged glossary writes nothing).
        viewModelScope.launch {
            g.glossary.observe().map { list -> list.map { it.term to it.misheard } }.distinctUntilChanged().collect {
                try { g.guesses.refreshGlossary(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            }
        }
    }

    val edits: StateFlow<List<TranscriptEditEntity>> = g.db.transcriptEdits().observe(id)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Reads the edits from the DB itself, not through [edits]: its empty start value would flash the unedited text. */
    val data: StateFlow<DetailData?> = DetailDataFlow().of(g.recordings.observe(id), g.db.transcriptEdits().observe(id))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The recording is gone. [data] alone is null before the first read too, which said "deleted" for a moment. */
    val missing: StateFlow<Boolean> = g.recordings.observe(id).map { it == null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val aiSpeakers = g.recordings.observeAliases(id)
        .map { rows -> rows.filter { it.origin == "ai" }.map { it.speaker }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Speakers whose voice was added on its own: "맞아요" confirms it. */
    val autoLearnedSpeakers = g.voiceStore.observeAutoSpeakers(id).map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Names the app found by voice. The origin alone does not tell: a name the user typed gets the same one once its voice is learned. */
    val foundByVoice: StateFlow<Set<String>> = combine(g.recordings.observeAliases(id), g.voiceStore.observeSpeakerVoices(id), g.voiceStore.observeProfiles()) { _, _, _ -> g.separation.foundByVoice(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val aliases: StateFlow<Map<String, String>> = g.recordings.observeAliases(id)
        .map { list -> list.associate { it.speaker to it.alias } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val highlights: StateFlow<List<HighlightEntity>> = g.recordings.observeHighlights(id)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val speakerVoices: StateFlow<List<io.github.stopthinkingman.kirok.data.db.SpeakerVoiceEntity>> =
        g.voiceStore.observeSpeakerVoices(id)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val voiceProfiles: StateFlow<List<io.github.stopthinkingman.kirok.data.db.VoiceProfileEntity>> =
        g.voiceStore.observeProfiles()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val askMessages: StateFlow<List<AskMessageEntity>> = g.recordings.observeAsk(id)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val allTags: StateFlow<List<String>> = g.recordings.observeAllTags()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Eager: Ask's Wi-Fi pre-check reads it even when no composable collects it (v3.1 §1.6).
    val settings: StateFlow<AppSettings?> = g.settings.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** v3.1 §1.6: Wi-Fi only on + mobile data now → computed "Wi‑Fi 대기 중" on the status strip and pending chips. */
    val wifiWaiting: StateFlow<Boolean> = combine(g.settings.settings, NetworkGate.observeRoute(app)) { s, m ->
        WifiWait.showsWaiting(s.wifiOnly, m)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // ---- v0.11.0 speaker separation on this phone
    val separationJob: StateFlow<io.github.stopthinkingman.kirok.data.db.DiarizeJobEntity?> = g.db.diarizeJobs().observe(id)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The speaker line of a transcript without speakers, null while loading or with speakers. */
    val separationLine: StateFlow<SeparationRules.Line?> = combine(data, g.db.diarizeJobs().observe(id), g.sttModels.states) { d, job, states ->
        val t = d?.transcript?.takeIf { !d.rec.diarized } ?: return@combine null
        SeparationRules.line(
            t, job, d.rec.durationMs, supported = g.sttModels.canDiarize, model = g.sttModels.diarizeState(states),
            modelBytes = g.sttModels.diarizeDownloadBytes(),
            hasAudio = !io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(d.rec),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** "다시 나누기", its state, or null when this recording has none. */
    val separationAgain: StateFlow<SeparationRules.Line?> = combine(
        data, g.db.diarizeJobs().observe(id), g.sttModels.states, g.recordings.observeAliases(id), g.db.transcriptEdits().observe(id),
    ) { d, job, states, _, _ ->
        val t = d?.transcript?.takeIf { d.rec.diarized } ?: return@combine null
        SeparationRules.again(
            t, job, d.rec.durationMs, supported = g.sttModels.canDiarize, model = g.sttModels.diarizeState(states),
            modelBytes = g.sttModels.diarizeDownloadBytes(), hasAudio = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { g.voiceLearner.audioAvailable(d.rec) },
            user = g.separation.userWork(id),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun separateAgain(people: Int) = viewModelScope.launch {
        // Without the models the job waits for them and starts by itself.
        if (g.sttModels.diarizeState(g.sttModels.states.value) == io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState.Absent) g.sttModels.enqueueDiarizeInstall()
        g.separation.requestAgain(id, people)?.let { _events.tryEmit(DetailEvent.Message(it)) }
    }

    fun separate(action: SeparationRules.Action) = viewModelScope.launch {
        if (action == SeparationRules.Action.GET_MODEL) {
            g.sttModels.enqueueDiarizeInstall()
            wifiNotice()?.let { _events.tryEmit(DetailEvent.Message(it)) }
        }
        // Without the models the job waits for them and starts by itself. Nothing to ask for when it waits already.
        g.separation.request(id)?.let { _events.tryEmit(DetailEvent.Message(it)) }
    }

    /** Labels stored for this recording in any way: a new speaker must not take one of them. Asked of the database: the flows above are empty until someone watches them. */
    suspend fun newSpeaker(shown: Collection<String>): String = g.separation.newSpeaker(id, shown)

    val askState = MutableStateFlow<AskState>(AskState.Idle)
    private var askJob: Job? = null

    // ---- v3: summaries (chips), moments, edits
    val moments: StateFlow<List<MomentEntity>> = g.db.moments().observe(id)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The hint about speakers in the header: "어느 쪽이 나인가요?", "○○ 목소리로 기억하기" (one tap names the other speaker of
     * a two-person call and remembers the voice), or names for the speakers without one.
     */
    val voiceHint: StateFlow<io.github.stopthinkingman.kirok.voice.VoiceHint?> = combine(
        // Not the state flows above: their empty start value would ask "어느 쪽이 나인가요?" for a moment although it is known.
        data, g.recordings.observeAliases(id), g.voiceStore.observeSpeakerVoices(id), g.voiceStore.observeProfiles(), g.settings.settings,
    ) { d, aliasRows, voices, profiles, s ->
        val rec = d?.rec ?: return@combine null
        val t = d.transcript ?: return@combine null
        if (!rec.diarized) return@combine null
        val spec = io.github.stopthinkingman.kirok.voice.VoiceModels.byId(s.voiceModelId) ?: io.github.stopthinkingman.kirok.voice.VoiceModels.default
        val effective = d.effective
        val speakers = io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.speakers(effective)
        val effectiveBy = effective.associateBy { it.wordStart }
        val utterances = t.utterances().map { u ->
            io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Utterance(effectiveBy[u.wordStart]?.speaker ?: u.speaker, u.startMs, u.endMs)
        }
        val hasAudio = !io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(rec.mediaUri)
        val aliasBy = aliasRows.associateBy { it.speaker }
        val voiceBy = voices.associateBy { it.speaker }
        val self = profiles.filter { it.isSelf }
        val isCall = rec.source == io.github.stopthinkingman.kirok.data.model.RecordingSource.CALL || rec.type == RecordingType.CALL
        val states = speakers.map { sp ->
            io.github.stopthinkingman.kirok.voice.VoiceLearnRules.SpeakerState(
                sp, aliasBy[sp]?.alias.orEmpty(), aliasBy[sp]?.profileId, voiceBy[sp]?.decision, voiceBy[sp]?.matchedProfileId,
                guessed = aliasBy[sp]?.origin == "ai",
            )
        }
        val oneTap = io.github.stopthinkingman.kirok.voice.VoiceLearnRules.oneTapChip(
            enabled = s.voiceIdEnabled,
            modelReady = g.voiceModels.isReady(spec),
            isCall = isCall,
            counterpart = rec.counterpart,
            speakers = states,
            selfProfileIds = self.map { it.id }.toSet(),
            selfNames = self.map { it.name }.toSet() + "나",
            canLearn = { sp ->
                io.github.stopthinkingman.kirok.voice.VoiceLearnRules.learnable(
                    voiceBy[sp]?.decision, hasAudio, io.github.stopthinkingman.kirok.voice.VoiceLearnRules.spansFor(utterances, sp).totalMs,
                )
            },
        )
        io.github.stopthinkingman.kirok.voice.VoiceHints.of(
            io.github.stopthinkingman.kirok.voice.VoiceHints.Input(
                enabled = s.voiceIdEnabled, isCall = isCall, counterpart = rec.counterpart, speakers = states,
                guessed = aliasRows.filter { it.origin == "ai" }.map { it.speaker }.toSet(),
                labels = SpeakerLabels.defaults(EffectiveTranscript.ids(effective), aliasBy.mapValues { it.value.alias }), utterances = utterances, hasSelfProfile = self.isNotEmpty(),
                hasAudio = hasAudio && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { g.voiceLearner.audioAvailable(rec) },
                closed = id in s.voiceChipClosed,
            ), oneTap,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun acceptVoiceChip(chip: io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Chip) = saveAliases(mapOf(chip.speaker to chip.name))

    private val voiceProgress = combine(g.voiceLearner.working, g.voiceLearner.failed, g.voiceModels.anyChange()) { w, f, _ -> w to f }

    /** What the speaker sheet says about each voice. Empty until it is known. */
    val voiceFacts: StateFlow<Map<String, io.github.stopthinkingman.kirok.voice.VoiceStatus.Facts>> = combine(
        combine(data, g.settings.settings) { d, s -> d to s },
        g.recordings.observeAliases(id), g.voiceStore.observeSpeakerVoices(id), g.voiceStore.observeProfiles(), voiceProgress,
    ) { (d, s), aliasRows, voices, profiles, (working, failed) ->
        if (d == null) emptyMap()
        else g.voiceLearner.facts(d.rec, d.effective, s, aliasRows, voices, profiles, working, failed)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Goes on when the screen is left. */
    fun registerPair(me: String, other: String, otherName: String) { g.voiceLearner.registerPairInBackground(id, me, other, otherName) }

    fun closeVoiceHint() = viewModelScope.launch { g.settings.closeVoiceChip(id) }


    val templates: StateFlow<List<SummaryTemplateEntity>> = g.db.summaryTemplates().observeActive()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val chips: StateFlow<List<SummaryChip>> = combine(g.summaries.observe(id), data, moments) { rows, d, ms ->
        val notesHash = SummaryPlanner.notesHash(
            SummaryPlanner.notes(ms, d?.rec?.userNote),
        )
        rows.map { r ->
            SummaryChip(
                r, g.summaries.result(r),
                transcriptStale = r.resultJson != null && SummaryPlanner.transcriptStale(r.inputRev, d?.rec?.transcriptRev ?: 0),
                notesStale = r.resultJson != null && r.inputNotesHash != null && SummaryPlanner.notesStale(r.inputNotesHash, notesHash),
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Selected chip (null → primary). */
    val selectedSummary = MutableStateFlow<Long?>(null)

    val selectedChip: StateFlow<SummaryChip?> = combine(chips, selectedSummary) { list, sel ->
        list.firstOrNull { it.row.id == sel } ?: list.firstOrNull { it.row.isPrimary } ?: list.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val checkedTodos: StateFlow<Set<String>> = selectedChip.map { g.summaries.checks(it?.row) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Detail chip "요약 추가" / "다시 만들기": never changes the recording state once it is DONE (§6.1). */
    fun requestSummary(key: String, provider: String?, includeMap: Boolean) = viewModelScope.launch {
        val rec = g.recordings.get(id) ?: return@launch
        val s = g.settings.current()
        val templates = g.db.summaryTemplates().active().associateBy { it.id }
        val choice = SummaryPlanner.forKey(key, s.bridgeCapabilities) { templates[it] }
        if (choice == null) { _events.tryEmit(DetailEvent.Message("PC 브리지를 업데이트하면 사용할 수 있어요")); return@launch }
        if (rec.state != RecordingState.DONE) {
            val t = TemplateKey.parse(key)
            if (t is TemplateKey.Builtin) resummarize(t.type, provider, includeMap)
            else _events.tryEmit(DetailEvent.Message("첫 요약이 끝난 뒤 추가할 수 있어요"))
            return@launch
        }
        try {
            val row = g.summaries.request(id, choice, provider, includeMap)
            selectedSummary.value = row.id
            g.separation.summaries.byUser(id)
            _events.tryEmit(DetailEvent.Message(wifiNotice() ?: "${choice.name} 요약을 만듭니다 · 기존 요약은 그대로 유지됩니다"))
        } catch (e: TooManySummaries) {
            _events.tryEmit(DetailEvent.Message(e.message ?: "요약이 너무 많습니다"))
        }
    }

    val glossary: StateFlow<List<io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity>> = g.glossary.observe()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Transcript long-press "용어집에 추가" (§6.6). */
    fun addToGlossary(term: String, misheard: String?) = viewModelScope.launch {
        val e = io.github.stopthinkingman.kirok.data.glossary.GlossaryRules.clean(term, listOfNotNull(misheard), null, false) ?: return@launch
        try {
            g.glossary.save(e)
            _events.tryEmit(DetailEvent.Message("용어집에 추가했습니다 · 새 전사·요약부터 적용됩니다"))
        } catch (x: io.github.stopthinkingman.kirok.data.glossary.GlossaryFull) {
            _events.tryEmit(DetailEvent.Message(x.message.orEmpty()))
        }
    }

    // ---- 정리본 (§6.4 Auto Polish): read-only layer, bridge batches or on-device quick polish
    val polished: StateFlow<List<io.github.stopthinkingman.kirok.data.db.PolishedUtteranceEntity>> = g.db.polished().observe(id)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val polishProgress = MutableStateFlow<io.github.stopthinkingman.kirok.data.polish.PolishProgress?>(null)
    private var polishJob: Job? = null

    fun startPolish(list: List<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance>) {
        if (polishJob?.isActive == true) return
        polishJob = viewModelScope.launch {
            val rec = g.recordings.get(id) ?: return@launch
            val s = g.settings.current()
            val client = g.bridge(s)
            val runner = io.github.stopthinkingman.kirok.data.polish.PolishRunner(g.db, { client.polish(it) }, mayBridge = { bridgeAllowedNow() })
            try {
                val r = runner.run(id, rec.audioSha256 ?: io.github.stopthinkingman.kirok.util.Hashing.sha256Hex(rec.transcriptText.orEmpty()), list, emptyList()) {
                    polishProgress.value = it
                }
                _events.tryEmit(DetailEvent.Message(io.github.stopthinkingman.kirok.data.polish.PolishRules.doneMessage(r)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: io.github.stopthinkingman.kirok.data.polish.PolishRunner.PausedForWifi) {
                _events.tryEmit(DetailEvent.Message(WifiWait.POLISH_PAUSED))
            } catch (e: io.github.stopthinkingman.kirok.network.bridge.BridgeException.WifiOnlyHold) {
                // Last-moment gate in the client: this batch was not sent; finished batches stay saved.
                _events.tryEmit(DetailEvent.Message(WifiWait.POLISH_PAUSED))
            } catch (e: Exception) {
                ReportCodes.bridge(e).let { ErrorReporter.report(ReportDomain.CORRECT, it.code, it.httpStatus, e) }
                _events.tryEmit(DetailEvent.Message("정리를 멈췄습니다 · 다시 누르면 이어서 합니다 (${AskErrors.messageKo(e)})"))
            } finally {
                polishProgress.value = null
            }
        }
    }

    /** v3.1 W2: latest settings + current network, checked right before anything goes to the bridge. */
    private suspend fun bridgeAllowedNow(): Boolean =
        UploadPolicy.routeAllowedNow(
            wifiOnly = { g.settings.current().wifiOnly },
            route = { NetworkGate.route(getApplication()) },
        )

    /** Shown after a manual transcribe/summary request that the workers will hold until Wi-Fi (§1.6). */
    private suspend fun wifiNotice(): String? = if (bridgeAllowedNow()) null else WifiWait.QUEUED_SNACK

    fun cancelPolish() { polishJob?.cancel(); polishJob = null; polishProgress.value = null }

    // ---- transcript corrections (§6.4): overlay only, never a re-transcription
    private val editor: TranscriptEditor get() = g.guesses.editor
    fun editText(wordStart: Int, text: String?) = viewModelScope.launch {
        // The text right before this edit, so a pair the utterance already had is not counted again (M2).
        val before = data.value?.effective?.firstOrNull { it.wordStart == wordStart }
        editor.setText(id, wordStart, text)
        if (before != null) {
            val after = text?.trim()?.takeIf { it.isNotEmpty() } ?: before.originalText
            noteTerms(TermSuggestRules.newPairs(before.originalText, before.text, after), TermSuggestRules.SOURCE_EDIT)
        }
    }
    fun setUtteranceSpeaker(wordStarts: List<Int>, speaker: String?) = viewModelScope.launch { editor.setSpeaker(id, wordStarts, speaker) }
    fun revertEdit(wordStart: Int) = viewModelScope.launch { editor.revert(id, wordStart) }
    fun replaceAll(find: String, replace: String) = viewModelScope.launch {
        val n = editor.replaceAll(id, find, replace)
        _events.tryEmit(DetailEvent.Message("발화 ${n}개를 고쳤습니다"))
        if (n > 0) TermSuggestRules.pairFromReplace(find, replace)?.let { noteTerms(listOf(it), TermSuggestRules.SOURCE_REPLACE) }
    }

    // ---- M2 추측 보정 (review only: nothing here reaches the transcript until accepted)
    val pendingGuesses: StateFlow<List<io.github.stopthinkingman.kirok.data.db.CorrectionGuessEntity>> = g.guesses.observePending(id)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun acceptGuesses(ids: List<Long>) = viewModelScope.launch {
        val r = runCatching { g.guesses.accept(id, ids) }.getOrNull()
        val n = r?.count ?: 0
        _events.tryEmit(DetailEvent.Message(if (n > 0) "추측 보정 ${n}곳을 반영했습니다" else "반영할 추측이 없습니다 · 글이 바뀌었을 수 있어요"))
        // M3 §4.5: an accepted AI pair is recorded once (the accept's own text change is not a manual edit). At most one
        // snackbar per accept, also for "모두 수락"; the rest wait in the glossary screen's "추천" group.
        val notes = io.github.stopthinkingman.kirok.data.correct.CorrectRules.termNotes(r?.applied.orEmpty())
        val shown = notes.groupBy({ it.second }, { it.first }).flatMap { (source, pairs) ->
            runCatching { g.termSuggestions.note(pairs, source) }.getOrDefault(emptyList())
        }
        shown.firstOrNull()?.let { _events.tryEmit(DetailEvent.SuggestTerm(it.id, it.misheard, it.term)) }
    }

    // ---- M3 AI 보정(추측): only the button starts it; results are PENDING guesses until accepted
    val correctProgress = MutableStateFlow<io.github.stopthinkingman.kirok.data.correct.CorrectRules.Progress?>(null)
    private var correctJob: Job? = null

    fun startCorrect(list: List<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance>) {
        if (correctJob?.isActive == true) return
        correctJob = viewModelScope.launch {
            val rec = g.recordings.get(id) ?: return@launch
            val s = g.settings.current()
            if (!s.bridgeConfigured || !s.bridgeCapabilities.correct) return@launch
            val client = g.bridge(s)
            // The same gates as the polish: Wi-Fi only before every batch, and again in the client right before the POST.
            val runner = io.github.stopthinkingman.kirok.data.correct.CorrectRunner(
                call = { client.correct(it) },
                store = { rid, hashes, items -> g.guesses.putAi(rid, hashes, items) },
                glossary = { text -> io.github.stopthinkingman.kirok.data.glossary.GlossaryRules.forBridge(g.db.glossary().all(), text) },
                mayBridge = { bridgeAllowedNow() },
            )
            try {
                val r = runner.run(id, rec.audioSha256 ?: io.github.stopthinkingman.kirok.util.Hashing.sha256Hex(rec.transcriptText.orEmpty()), list, emptyList()) {
                    correctProgress.value = it
                }
                _events.tryEmit(DetailEvent.Message(io.github.stopthinkingman.kirok.data.correct.CorrectRules.doneMessage(r)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: io.github.stopthinkingman.kirok.data.correct.CorrectRunner.PausedForWifi) {
                _events.tryEmit(DetailEvent.Message(WifiWait.CORRECT_PAUSED))
            } catch (e: io.github.stopthinkingman.kirok.network.bridge.BridgeException.WifiOnlyHold) {
                _events.tryEmit(DetailEvent.Message(WifiWait.CORRECT_PAUSED))
            } catch (e: Exception) {
                ReportCodes.bridge(e).let { ErrorReporter.report(ReportDomain.CORRECT, it.code, it.httpStatus, e) }
                _events.tryEmit(DetailEvent.Message(io.github.stopthinkingman.kirok.data.correct.CorrectRules.errorMessage(AskErrors.messageKo(e))))
            } finally {
                correctProgress.value = null
            }
        }
    }

    fun cancelCorrect() { correctJob?.cancel(); correctJob = null; correctProgress.value = null }

    fun rejectGuesses(ids: List<Long>) = viewModelScope.launch { runCatching { g.guesses.reject(id, ids) } }

    // ---- M2 단어 등록 추천
    private suspend fun noteTerms(pairs: List<TermSuggestRules.Pair2>, source: String) {
        if (pairs.isEmpty()) return
        val shown = runCatching { g.termSuggestions.note(pairs, source) }.getOrDefault(emptyList())
        // One snackbar per action: the first pair; the rest wait in the glossary screen's "추천" group.
        shown.firstOrNull()?.let { _events.tryEmit(DetailEvent.SuggestTerm(it.id, it.misheard, it.term)) }
    }

    fun addSuggestedTerm(suggestionId: Long) = viewModelScope.launch {
        if (!g.settings.current().termNoticeShown) g.settings.setTermNoticeShown()
        val msg = when (val r = g.termSuggestions.add(suggestionId)) {
            io.github.stopthinkingman.kirok.data.guess.TermSuggestStore.AddResult.Added -> {
                runCatching { g.guesses.refreshGlossary(id) }
                "용어집에 등록했습니다"
            }
            io.github.stopthinkingman.kirok.data.guess.TermSuggestStore.AddResult.TooManyMisheard -> io.github.stopthinkingman.kirok.data.guess.TermSuggestStore.TOO_MANY_MISHEARD
            is io.github.stopthinkingman.kirok.data.guess.TermSuggestStore.AddResult.Full -> r.message
            io.github.stopthinkingman.kirok.data.guess.TermSuggestStore.AddResult.Missing -> return@launch
        }
        _events.tryEmit(DetailEvent.Message(msg))
    }
    suspend fun aliasPresets(): List<String> = g.db.speakerAliases().topAliases()
    /** Names save immediately; each named speaker's voice is remembered in the background (no checkbox). */
    fun saveAliases(names: Map<String, String>, shown: Map<String, String> = emptyMap()) {
        if (names.isNotEmpty() || shown.isNotEmpty()) g.voiceLearner.renameInBackground(id, names, shown)
    }

    fun acceptVoiceCandidate(speaker: String, profileId: Long) = viewModelScope.launch {
        runCatching { g.voiceStore.book.accept(id, speaker, profileId, g.settings.current().voiceModelId) }
            .onSuccess { _events.tryEmit(DetailEvent.Message(if (it) "음성 지문으로 화자 이름을 저장했습니다" else "화자 이름을 저장하지 못했습니다")) }
            .onFailure { _events.tryEmit(DetailEvent.Message("화자 이름을 저장하지 못했습니다")) }
    }

    fun rejectVoiceCandidate(speaker: String) = viewModelScope.launch {
        g.voiceStore.rejectCandidate(id, speaker)
        _events.tryEmit(DetailEvent.Message("음성 지문 후보를 제외했습니다"))
    }

    fun registerSelfVoice(speaker: String) { g.voiceLearner.registerSelfInBackground(id, speaker) }

    // ---- moments (§6.3)
    fun addMoment(tMs: Long, text: String?) = viewModelScope.launch {
        g.moments.mark(id, null, tMs, text, MomentEntity.ORIGIN_PLAYBACK)
    }
    fun setMomentText(mid: Long, text: String?) = viewModelScope.launch { g.moments.setText(mid, text) }
    fun deleteMoment(mid: Long) = viewModelScope.launch { g.moments.delete(mid) }
    fun attachPhoto(tMs: Long, uri: android.net.Uri, deleteSource: Boolean) = viewModelScope.launch {
        try {
            val r = g.moments.attachPhoto(id, null, tMs, uri, deleteSource, MomentEntity.ORIGIN_PLAYBACK)
            _events.tryEmit(DetailEvent.Message(if (r == null) "사진을 읽지 못했습니다" else "사진을 첨부했습니다 (위치 정보 제거)"))
        } catch (e: TooManyPhotos) {
            _events.tryEmit(DetailEvent.Message(e.message ?: "사진이 너무 많습니다"))
        }
    }
    fun photoFile(rel: String) = g.photos.file(rel)

    fun regenerate(chip: SummaryChip) = requestSummary(chip.row.templateKey, chip.row.requestedProvider, chip.row.includeMindmap != false)
    fun setPrimary(chip: SummaryChip) = viewModelScope.launch { g.summaries.setPrimary(chip.row.id) }
    fun deleteSummary(chip: SummaryChip) = viewModelScope.launch {
        g.summaries.delete(chip.row.id)
        if (selectedSummary.value == chip.row.id) selectedSummary.value = null
    }

    // ---- speakers

    // ---- processing
    fun resummarize(template: RecordingType, provider: String?, includeMap: Boolean) = viewModelScope.launch {
        val moved = g.recordings.transition(id, RecordingState.SUMMARY_PENDING, "다시 요약 대기 중") {
            it.copy(summaryTemplate = template, summaryProvider = provider, includeMindmap = includeMap)
        }
        if (moved != null) {
            g.separation.summaries.byUser(id)
            _events.tryEmit(DetailEvent.Message(wifiNotice() ?: "${template.labelKo} 템플릿으로 다시 요약합니다"))
        } else _events.tryEmit(DetailEvent.Message("지금은 다시 요약할 수 없어요 (처리 중)"))
    }

    /** A recording that was sent in pieces and stopped, or whose record of it cannot be read: "다시 시도" goes on, this does not. */
    val canRestart: StateFlow<Boolean> = data.map { d ->
        d != null && d.rec.state == RecordingState.NEEDS_ACTION && d.rec.transcriptText == null && g.sends.canRestart(id)
    }.flowOn(kotlinx.coroutines.Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun restart() = viewModelScope.launch {
        val rec = g.recordings.get(id)?.takeIf { it.state == RecordingState.NEEDS_ACTION && it.transcriptText == null } ?: return@launch
        val ready = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { g.sends.restart(rec.id); g.pieces.delete(rec.id) }.isSuccess
        }
        if (ready) retry() else _events.tryEmit(DetailEvent.Message("저장 공간이 부족해 다시 시작하지 못했습니다"))
    }

    fun retry() = viewModelScope.launch {
        val rec = g.recordings.get(id) ?: return@launch
        if (rec.transcriptText == null && io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(rec)) {
            _events.tryEmit(DetailEvent.Message(io.github.stopthinkingman.kirok.data.backup.RestoredAudio.MISSING_REASON)); return@launch
        }
        if (rec.transcriptText == null) {
            // Its count starts anew, but only once: the second of two quick presses finds it on its way.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { io.github.stopthinkingman.kirok.worker.UserRetry.start(g, id, explicit = true) } ?: return@launch
            WorkScheduler.enqueueTranscribe(getApplication())
        } else {
            g.recordings.transition(id, RecordingState.SUMMARY_PENDING, "다시 시도 대기 중") { it.copy(attempts = 0, autoEligible = false) } ?: return@launch
            g.separation.summaries.byUser(id)
        }
        io.github.stopthinkingman.kirok.worker.Notifications.cancelAction(getApplication(), id)
        wifiNotice()?.let { _events.tryEmit(DetailEvent.Message(it)) }
    }

    /**
     * v0.4.0 §6.5 ③ "연결하기": the picked file is connected only when its bytes hash to this recording's SHA (B4).
     * Nothing is queued; the recording keeps its restored state.
     */
    fun linkAudio(uri: android.net.Uri) = viewModelScope.launch {
        val app = getApplication<Application>()
        val rec = g.recordings.get(id) ?: return@launch
        val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val sha = app.contentResolver.openInputStream(uri)?.use { io.github.stopthinkingman.kirok.data.backup.BackupFormat.sha256(it) }
                if (sha == null || sha != rec.audioSha256) return@runCatching false
                app.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val linked = g.backup.repoint(id, io.github.stopthinkingman.kirok.util.MediaUris.canonical(uri.toString()))
                if (!linked) runCatching { app.contentResolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                linked
            }.getOrDefault(false)
        }
        _events.tryEmit(DetailEvent.Message(if (ok) "원본 오디오를 연결했습니다" else "이 녹음의 원본과 다른 파일입니다"))
    }

    /** §6.5 ②: downloads this (and every other) missing audio from the PC backup, Wi-Fi only. */
    fun fetchAudio() {
        WorkScheduler.enqueueRestoreAudio(getApplication(), download = true)
        _events.tryEmit(DetailEvent.Message("Wi‑Fi에서 PC 백업의 원본을 받습니다"))
    }

    /** Transcribe a skipped / held one (the UI shows the estimated cost first). */
    fun process() = viewModelScope.launch {
        if (io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(g.recordings.get(id)?.mediaUri)) {
            _events.tryEmit(DetailEvent.Message(io.github.stopthinkingman.kirok.data.backup.RestoredAudio.MISSING_REASON)); return@launch
        }
        g.recordings.transition(id, RecordingState.QUEUED, "처리 대기 중") { it.copy(interactionId = null, autoEligible = false) }
            ?.let {
                WorkScheduler.enqueueTranscribe(getApplication())
                wifiNotice()?.let { m -> _events.tryEmit(DetailEvent.Message(m)) }
            }
    }

    // ---- organize
    fun toggleStar() = viewModelScope.launch {
        val cur = data.value?.rec ?: return@launch
        g.recordings.setStarred(listOf(id), !cur.starred)
    }
    val collections: StateFlow<List<io.github.stopthinkingman.kirok.data.db.CollectionEntity>> = g.organize.collections()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    fun moveToCollection(collectionId: Long?) = viewModelScope.launch { g.organize.move(listOf(id), collectionId) }

    /** §6.7: never send this recording in a multi-recording question. */
    fun setNoSink(excluded: Boolean) = viewModelScope.launch {
        g.settings.setSummaryNoSink(id, excluded)
        // Taken out of the web library and the readable files, or put back.
        g.library.changed()
        io.github.stopthinkingman.kirok.worker.WorkScheduler.backupIfActive(g.appContext, g.settings.current())
        _events.tryEmit(DetailEvent.Message(if (excluded) "이 녹음은 PC 자동 저장에서 제외합니다" else "이 녹음은 PC 자동 저장에 포함합니다"))
    }

    fun deliverToSinks() = viewModelScope.launch {
        try {
            val n = io.github.stopthinkingman.kirok.data.summaries.SummaryDelivery.deliverOne(g, id)
            _events.tryEmit(DetailEvent.Message(
                when {
                    n > 0 -> "PC에 다시 저장을 요청했습니다 (요약 ${n}개)"
                    n == io.github.stopthinkingman.kirok.data.summaries.SummaryDelivery.EXCLUDED -> "PC 자동 저장에서 제외한 녹음입니다. 먼저 제외를 풀어 주세요"
                    else -> "PC에 저장할 요약이 없습니다"
                },
            ))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _events.tryEmit(DetailEvent.Message(io.github.stopthinkingman.kirok.data.summaries.SummaryDelivery.errorMessage(e)))
        }
    }

    fun setAskExcluded(excluded: Boolean) = viewModelScope.launch {
        g.db.recordings().setAskExcluded(id, excluded, System.currentTimeMillis())
        _events.tryEmit(DetailEvent.Message(if (excluded) "전체 질문에서 제외했습니다" else "전체 질문에 다시 포함합니다"))
    }
    private var saving: kotlinx.coroutines.Job? = null
    fun setTitle(t: String) = viewModelScope.launch { g.recordings.setTitle(id, t) }.also { saving = it }
    fun setNote(n: String) = viewModelScope.launch { g.recordings.setNote(id, n) }.also { saving = it }
    fun setTags(tags: List<String>) = viewModelScope.launch { g.recordings.setTags(id, tags) }.also { saving = it }

    /** While [field] is open for editing, what the web changed in it waits; also until the last change is saved. */
    fun editing(field: String): () -> Unit {
        EditsOnScreen.begin(id, field)
        return { (saving ?: kotlinx.coroutines.Job().apply { complete() }).invokeOnCompletion { EditsOnScreen.end(id, field) } }
    }
    fun toggleHighlight(startMs: Long, endMs: Long, text: String) = viewModelScope.launch {
        val exists = highlights.value.any { it.startMs == startMs }
        g.recordings.toggleHighlight(id, startMs, endMs, text, exists)
    }
    fun toggleTodo(key: String) = viewModelScope.launch {
        val row = selectedChip.value?.row ?: return@launch
        g.summaries.toggleTodo(row.id, key)
    }
    fun jumpTo(ms: Long) { _events.tryEmit(DetailEvent.JumpTo(ms)) }

    val canDelete: Boolean get() = data.value?.rec?.let(RecordingDeleter::canDelete) ?: false

    fun delete() = viewModelScope.launch {
        val title = data.value?.rec?.let { it.title ?: it.displayName } ?: "녹음"
        val batch = g.deletes.delete(listOf(id), "'$title'")
        if (batch == null || batch.ids.isEmpty()) _events.tryEmit(DetailEvent.Message("처리가 끝나면 삭제할 수 있어요"))
    }

    // ---- Ask AI
    /**
     * Returns false when nothing was sent and the caller must keep the input (Wi-Fi only on mobile data, §1.6).
     * The check is repeated right before sending with the latest settings (W2).
     */
    fun ask(question: String, provider: AskProvider): Boolean {
        val q = question.trim().take(AskRequest.MAX_QUESTION)
        if (q.isEmpty() || askState.value is AskState.Waiting) return false // one at a time (subscription quota)
        val d = data.value ?: return false
        if (!UploadPolicy.bridgeAllowed(
                NetworkGate.route(getApplication()), settings.value?.wifiOnly == true)) {
            askState.value = AskState.Failed(q, WifiWait.ASK_BLOCKED) // visible inside the sheet
            return false
        }
        askJob = viewModelScope.launch {
            askState.value = AskState.Waiting(q, System.currentTimeMillis())
            try {
                val s = g.settings.current()
                if (!bridgeAllowedNow()) { askState.value = AskState.Failed(q, WifiWait.ASK_BLOCKED); return@launch }
                val aliases = EffectiveTranscript.names(d.effective, aliases.value)
                val transcript = if (d.transcript != null) EffectiveTranscript.format(d.effective, aliases) else d.rec.transcriptText.orEmpty()
                val history = AskLogic.history(g.recordings.askHistory(id))
                val req = AskRequest(
                    provider = provider.wire,
                    question = q,
                    transcript = transcript,
                    summary = (selectedChip.value?.result ?: d.summary)?.toPlainText(),
                    history = history,
                    meta = AskMeta(
                        titleHint = d.rec.title ?: d.rec.displayName,
                        durationSec = d.rec.durationMs / 1000.0,
                        recordedAt = d.rec.recordedAtMs?.let { Instant.ofEpochMilli(it).toString() },
                        speakers = EffectiveTranscript.speakers(d.effective).map { SpeakerLabels.display(it, aliases) },
                    ),
                    fallbackOrder = emptyList(),
                    glossary = if (s.bridgeCapabilities.glossary) io.github.stopthinkingman.kirok.data.glossary.GlossaryRules.forBridge(g.glossary.all(), transcript).takeIf { it.isNotEmpty() } else null,
                )
                val r = g.bridgeAsk(s).ask(req)
                val utterances = d.transcript?.utterances().orEmpty()
                val citations = r.citations.take(4).map { c ->
                    val checked = AskLogic.check(c, utterances, d.rec.durationMs)
                    AskCitation(checked.label, checked.quote)
                }
                g.recordings.addExchange(
                    AskMessageEntity(recordingId = id, role = AskMessageEntity.ROLE_USER, text = q),
                    AskMessageEntity(
                        recordingId = id, role = AskMessageEntity.ROLE_ASSISTANT, text = r.answer,
                        citationsJson = json.encodeToString(CitationsJson.serializer(), CitationsJson(citations, r.followUps.take(3))),
                        provider = r.providerUsed,
                    ),
                )
                askState.value = AskState.Idle
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ReportCodes.bridge(e).let { ErrorReporter.report(ReportDomain.ASK, it.code, it.httpStatus, e) }
                askState.value = AskState.Failed(q, AskErrors.messageKo(e))
            }
        }
        return true
    }

    /** Closing the sheet cancels the HTTP call (the bridge stops the CLI via request context). */
    fun cancelAsk() { askJob?.cancel(); askJob = null; askState.value = AskState.Idle }
    fun clearAsk() = viewModelScope.launch { g.recordings.clearAsk(id) }

    fun parseCitations(m: AskMessageEntity): CitationsJson =
        m.citationsJson?.let { runCatching { json.decodeFromString(CitationsJson.serializer(), it) }.getOrNull() } ?: CitationsJson()

    fun effectiveType(): RecordingType? = data.value?.rec?.let { Format.effectiveType(it) }

    companion object {
        fun factory(app: Application, id: Long): ViewModelProvider.Factory = viewModelFactory {
            initializer { DetailViewModel(app, id) }
        }
    }
}

/** Stored per assistant message: citations + follow-up chips. */
@kotlinx.serialization.Serializable
data class CitationsJson(val citations: List<AskCitation> = emptyList(), val followUps: List<String> = emptyList())

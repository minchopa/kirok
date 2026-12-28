package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.backup.RestoredAudio
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity
import io.github.stopthinkingman.kirok.data.db.SpeakerVoiceEntity
import io.github.stopthinkingman.kirok.data.db.VoiceProfileEntity
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Zero-friction voice learning (one place for every entry point): naming a speaker in a recording remembers that
 * speaker's voice in the background; the call chip and the add-someone screen use the same path.
 *
 * Profiles are created only here, by user actions (a typed, tapped or kept name), never from an AI guess the user has not saved. A very sure automatic
 * match may add a sample to an existing profile ([VoiceAutoLearn]). Audio is decoded in memory only. Every failure is
 * told in the words of [VoiceMessages].
 */
class VoiceLearner(private val graph: AppGraph, private val scope: CoroutineScope) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    /** Names are saved in the order they were tapped: the last one stays. */
    private val names = Mutex()
    private val _events = MutableSharedFlow<VoiceMessage>(extraBufferCapacity = 8)

    /** User-visible results ("○○ 목소리를 기억했어요"), shown as a snackbar by the app shell. */
    val events: SharedFlow<VoiceMessage> = _events.asSharedFlow()

    /** What a saved name waits for until its voice is learned. */
    enum class Waits { MODEL, DOWNLOAD, RESTORE }

    data class Outcome(val plan: VoiceLearnRules.Plan, val learned: Boolean, val name: String, val waits: Waits? = null)

    data class Key(val recordingId: Long, val speaker: String)

    private val _working = MutableStateFlow<Set<Key>>(emptySet())
    /** Speakers whose voice is being learned after a tap, from that tap on. */
    val working: StateFlow<Set<Key>> = _working.asStateFlow()

    private val _failed = MutableStateFlow<Map<Key, VoiceLearnRules.Plan>>(emptyMap())
    /** How the last attempt for a speaker ended, when the voice was not learned. Gone with the process. */
    val failed: StateFlow<Map<Key, VoiceLearnRules.Plan>> = _failed.asStateFlow()

    /** Marks the speakers right away and runs [block] in the app's scope: it goes on when the screen is left. */
    private fun background(recordingId: Long, speakers: Collection<String>, block: suspend () -> Unit): Job {
        begin(recordingId, speakers)
        // Undispatched: it stands in line for [names] before the next tap can.
        return scope.launch(start = CoroutineStart.UNDISPATCHED) { try { block() } finally { end(recordingId, speakers) } }
    }

    private fun begin(recordingId: Long, speakers: Collection<String>) = _working.update { it + speakers.map { s -> Key(recordingId, s) } }
    private fun end(recordingId: Long, speakers: Collection<String>) = _working.update { it - speakers.map { s -> Key(recordingId, s) }.toSet() }

    /**
     * Saves the names right away and remembers the voices in the background (rename, speaker sheet, chip). [shown]: names the
     * user left as they are; those whose voice is missing are saved again ([VoiceStatus.keep]).
     */
    fun renameInBackground(recordingId: Long, typed: Map<String, String>, shown: Map<String, String> = emptyMap()): Job = background(recordingId, typed.keys) {
        var kept = emptySet<String>()
        try {
            val (entries, saved, gone) = names.withLock {
                val there = speakersOf(recordingId)
                val again = if (shown.isEmpty()) emptyMap() else attemptVoice(VoiceFail.DB) { keep(recordingId, shown - typed.keys) }.orEmpty()
                kept = again.keys
                begin(recordingId, kept)
                val mine = (typed + again).filterKeys { it in there }
                Triple(note(recordingId, mine), mine.mapValues { (speaker, raw) -> saveName(recordingId, speaker, raw) }, (typed - there).values.map(::gone))
            }
            VoiceMessages.forOutcomes(saved.map { (speaker, name) -> learn(recordingId, speaker, name, entries[speaker]) } + gone).forEach { tell(it) }
        } finally {
            end(recordingId, kept)
        }
    }

    private suspend fun keep(recordingId: Long, shown: Map<String, String>): Map<String, String> {
        val rec = graph.recordings.get(recordingId) ?: return emptyMap()
        val profiles = graph.voiceStore.profiles()
        val now = facts(
            rec, effectiveOf(recordingId, rec), graph.settings.current(), graph.db.speakerAliases().list(recordingId),
            graph.voiceStore.speakerVoices(recordingId), profiles, _working.value, _failed.value,
        )
        return VoiceStatus.keep(now, profiles.map { it.name }.toSet(), shown)
    }

    /** "어느 쪽이 나인가요?": me, and the other one when [otherName] is given. Both names are saved before either voice is learned. */
    fun registerPairInBackground(recordingId: Long, me: String, other: String, otherName: String): Job = background(recordingId, listOf(me, other)) {
        val (entries, name) = names.withLock {
            if (!speakersOf(recordingId).containsAll(listOf(me, other))) return@withLock null
            val e = note(recordingId, mapOf(me to SELF_NAME, other to otherName), self = me)
            saveName(recordingId, me, SELF_NAME)
            e to VoiceStore.cleanName(otherName).takeIf { it.isNotBlank() }?.let { saveName(recordingId, other, it) }
        } ?: return@background VoiceMessages.forOutcomes(listOf(gone(SELF_NAME))).forEach { tell(it) }
        val outcomes = listOfNotNull(learn(recordingId, me, SELF_NAME, entries[me], isSelf = true), name?.let { learn(recordingId, other, it, entries[other]) })
        VoiceMessages.forOutcomes(outcomes).forEach { tell(it) }
    }

    /**
     * That fingerprints are off is told once; from then on the line in the speaker sheet says it. Asking for a voice to be
     * registered (not only a name saved) is always answered: see [registerSelfInBackground].
     */
    private suspend fun tell(m: VoiceMessage) {
        if (m.action == VoiceMessage.Action.TURN_ON) {
            if (graph.settings.current().voiceOffTold) return
            graph.settings.setVoiceOffTold()
        }
        _events.tryEmit(m)
    }

    /**
     * Name [speaker] of [recordingId] as [rawName] (origin user), un-learn the clip from a previously linked profile
     * with another name, then enroll this speaker's voice under the new name when possible.
     */
    suspend fun nameAndLearn(recordingId: Long, speaker: String, rawName: String, announce: Boolean = true): Outcome {
        begin(recordingId, listOf(speaker))
        val outcome = try {
            val saved = names.withLock {
                if (speaker !in speakersOf(recordingId)) null
                else note(recordingId, mapOf(speaker to rawName))[speaker] to saveName(recordingId, speaker, rawName)
            }
            if (saved == null) gone(rawName) else learn(recordingId, speaker, saved.second, saved.first)
        } finally {
            end(recordingId, listOf(speaker))
        }
        if (announce) VoiceMessages.forOutcome(outcome)?.let { tell(it) }
        return outcome
    }

    /** "내 목소리로 등록" on a speaker of a recording. */
    fun registerSelfInBackground(recordingId: Long, speaker: String): Job = background(recordingId, listOf(speaker)) {
        val entries = names.withLock {
            if (speaker !in speakersOf(recordingId)) return@withLock null
            note(recordingId, mapOf(speaker to SELF_NAME), self = speaker).also {
                graph.voiceStore.book.named(recordingId, speaker, SELF_NAME) { graph.recordings.setAlias(recordingId, speaker, SELF_NAME) }
            }
        } ?: run { VoiceMessages.forOutcome(gone(SELF_NAME))?.let(_events::tryEmit); return@background }
        val outcome = learn(recordingId, speaker, SELF_NAME, entries[speaker], isSelf = true)
        val message = if (outcome.learned) VoiceMessage("내 목소리로 등록했습니다") else VoiceMessages.forOutcome(outcome)
        message?.let(_events::tryEmit)
    }

    /**
     * Speakers the recording has now. A sheet saves by the ids it opened with; a name for one that is gone would show up
     * nowhere, and count as the user's work that keeps the recording from being separated again.
     */
    private suspend fun speakersOf(recordingId: Long): Set<String> = withContext(Dispatchers.IO) {
        attemptVoice(VoiceFail.DB) { graph.recordings.get(recordingId) }?.let { utterancesOf(recordingId, it) }.orEmpty().mapNotNullTo(mutableSetOf()) { it.speaker }
    }

    private fun gone(name: String) = Outcome(VoiceLearnRules.Plan.SKIP_GONE, false, name)

    private suspend fun saveName(recordingId: Long, speaker: String, rawName: String): String {
        val name = VoiceStore.cleanName(rawName)
        val previous = attemptVoice(VoiceFail.DB) { graph.db.speakerAliases().list(recordingId).firstOrNull { it.speaker == speaker } }
        val prevProfile = previous?.profileId
        // In one transaction: a name without its old voice taken back would leave that voice with the wrong person.
        graph.voiceStore.book.named(recordingId, speaker, name) {
            graph.recordings.setAlias(recordingId, speaker, name)
            if (prevProfile != null && graph.voiceStore.profile(prevProfile)?.name != name) graph.voiceStore.forgetSpeakerSample(prevProfile, recordingId, speaker)
        }
        return name
    }

    /**
     * Enroll [speaker]'s voice as [name] (the alias is linked to the profile on success). [entry] is what [note] wrote down:
     * it goes once the attempt has ended, and stays when the voice has to wait.
     */
    private suspend fun learn(recordingId: Long, speaker: String, name: String, entry: PendingVoice?, isSelf: Boolean = false): Outcome = lock.withLock {
        withContext(Dispatchers.IO) {
            val o = learnLocked(recordingId, speaker, name, isSelf, entry)
            val waits = when (o.plan) {
                VoiceLearnRules.Plan.SKIP_MODEL_MISSING -> if (graph.voiceModels.installing(spec())) Waits.DOWNLOAD else Waits.MODEL
                VoiceLearnRules.Plan.SKIP_RESTORING -> Waits.RESTORE
                else -> null
            }
            if (waits == null && entry != null) attemptVoice(VoiceFail.DB) { graph.settings.changeVoicePending(entry, null) }
            // Not in the list any more: turned off meanwhile.
            val later = waits != null && entry != null && attemptVoice(VoiceFail.DB) { entry in graph.settings.voicePending() } == true
            _failed.update { if (o.learned || later || o.plan == VoiceLearnRules.Plan.SKIP_REVOKED) it - Key(recordingId, speaker) else it + (Key(recordingId, speaker) to o.plan) }
            // Inside the lock: from here on the entry belongs to whoever goes through the list.
            end(recordingId, listOf(speaker))
            if (later) o.copy(waits = waits) else o
        }
    }

    private suspend fun spec(): VoiceModelSpec = VoiceModels.byId(graph.settings.current().voiceModelId) ?: VoiceModels.default

    /**
     * Writes down whose voice is to be learned (never the name), before the names are saved: if the process ends, the next
     * start goes on from here. By speaker; empty when fingerprints are off or there is no transcript.
     */
    private suspend fun note(recordingId: Long, names: Map<String, String>, self: String? = null): Map<String, PendingVoice> {
        val real = names.mapValues { VoiceStore.cleanName(it.value) }.filterValues { it.isNotBlank() && !VoiceLearnRules.isDefaultLabel(it) }
        if (real.isEmpty()) return emptyMap()
        val t = attemptVoice(VoiceFail.DB) { graph.recordings.get(recordingId) }?.let(::transcriptOf) ?: return emptyMap()
        val at = System.nanoTime()
        val entries = real.mapValues { (sp, name) ->
            PendingVoice(recordingId, sp, VoicePending.key(t), isSelf = sp == self, at = at, name = VoicePending.nameKey(recordingId, sp, name))
        }
        val on = attemptVoice(VoiceFail.DB) { graph.settings.addVoicePending(*entries.values.toTypedArray()) } == true
        return if (on) entries else emptyMap()
    }

    /**
     * Learns the voices of names saved before the model was there, or whose learning was cut off: after an installation, at the app start, after a restore
     * and when turned on. One entry at a time, so that turning off in between empties the rest. Each voice once: an entry is
     * removed after its attempt, and one whose alias is linked already is only removed.
     */
    fun learnPendingInBackground(): Job = scope.launch {
        val outcomes = mutableListOf<Outcome>()
        attemptVoice(VoiceFail.DB) {
            val kept = mutableSetOf<PendingVoice>()
            while (true) outcomes += lock.withLock { withContext(Dispatchers.IO) { VoicePending.learnNext(PendingEnv(), kept) } } ?: break
        }
        VoiceMessages.forOutcomes(outcomes).forEach { tell(it) }
    }

    private inner class PendingEnv : VoicePending.Env {
        override suspend fun usable() = graph.settings.current().let { it.voiceIdEnabled && !it.restoreInProgress } && graph.voiceModels.prepare(spec())
        /** Without those a tap is working on: it finishes them itself. */
        override suspend fun all() = graph.settings.voicePending().filterNot { Key(it.recordingId, it.speaker) in _working.value }
        override suspend fun change(p: PendingVoice, to: PendingVoice?) { graph.settings.changeVoicePending(p, to) }
        override suspend fun now(p: PendingVoice) = nowOf(p)
        override suspend fun learn(p: PendingVoice, name: String, isSelf: Boolean) = learnLocked(p.recordingId, p.speaker, name, isSelf, p)
    }

    private suspend fun nowOf(p: PendingVoice): VoicePending.Now {
        val rec = graph.recordings.get(p.recordingId) ?: return VoicePending.Now(exists = false)
        val alias = graph.db.speakerAliases().list(p.recordingId).firstOrNull { it.speaker == p.speaker }
        return VoicePending.Now(
            exists = true, deleted = rec.deletedAtMs != null, key = transcriptOf(rec)?.let(VoicePending::key), alias = alias,
            profileName = alias?.profileId?.let { graph.voiceStore.profile(it)?.name },
        )
    }

    /** The permission to store this voice ([PendingVoice]) is still there. Without one from the start nothing is stored. */
    private suspend fun allowed(entry: PendingVoice?): Boolean = entry != null && entry in graph.settings.voicePending()

    private suspend fun learnLocked(recordingId: Long, speaker: String, name: String, isSelf: Boolean, entry: PendingVoice?): Outcome {
        val settings = graph.settings.current()
        if (name.isNotBlank() && !VoiceLearnRules.isDefaultLabel(name) && !allowed(entry)) return notAllowed(entry, name)
        if (settings.restoreInProgress) return Outcome(VoiceLearnRules.Plan.SKIP_RESTORING, false, name)
        val spec = VoiceModels.byId(settings.voiceModelId) ?: VoiceModels.default
        val rec = attemptVoice(VoiceFail.DB) { graph.recordings.get(recordingId) }
            ?: return Outcome(VoiceLearnRules.Plan.SKIP_NO_AUDIO, false, name)
        val utterances = utterancesOf(recordingId, rec)
        val stored = attemptVoice(VoiceFail.DB) { graph.voiceStore.speakerVoice(recordingId, speaker) }?.takeIf { it.modelId == spec.id }
        val spans = VoiceLearnRules.spansFor(utterances, speaker)
        val plan = VoiceLearnRules.plan(
            name = name,
            defaultLabel = SpeakerLabels.display(speaker),
            enabled = settings.voiceIdEnabled,
            modelReady = graph.voiceModels.prepare(spec),
            storedDecision = stored?.decision,
            audioAvailable = audioAvailable(rec),
            usableSpeechMs = spans.totalMs,
        )
        if (plan == VoiceLearnRules.Plan.SKIP_TOO_SHORT) VoiceDiag.note(VoiceFail.TOO_SHORT)
        val result = VoiceLearnRules.carryOut(
            plan,
            extract = {
                attemptVoice(VoiceFail.EMBED) { extract(rec, speaker, spans, spec) }?.let { entity ->
                    if (entity.decision == VoiceMatcher.DECISION_UNRELIABLE) VoiceDiag.note(VoiceFail.INCONSISTENT)
                    attemptVoice(VoiceFail.DB) { graph.voiceStore.saveSpeakerVoice(entity) { allowed(entry) } }
                    entity.decision
                }
            },
            register = { register(recordingId, speaker, name, isSelf, entry) },
        )
        // Turned off while this ran: nothing was stored, and that is the reason to tell.
        val off = !result.learned && plan != VoiceLearnRules.Plan.SKIP_DISABLED && VoiceMessages.forPlan(result.plan) != null &&
            !graph.settings.current().voiceIdEnabled
        if (!off && !result.learned && entry != null && !allowed(entry)) return notAllowed(entry, name)
        return Outcome(if (off) VoiceLearnRules.Plan.SKIP_DISABLED else result.plan, result.learned, name)
    }

    private suspend fun notAllowed(entry: PendingVoice?, name: String) = Outcome(
        when {
            entry == null || !graph.settings.current().voiceIdEnabled -> VoiceLearnRules.Plan.SKIP_DISABLED
            else -> VoiceLearnRules.Plan.SKIP_REVOKED
        }, false, name,
    )

    private suspend fun register(recordingId: Long, speaker: String, name: String, isSelf: Boolean, entry: PendingVoice?): Boolean =
        attemptVoice(VoiceFail.DB) {
            graph.voiceStore.book.register(recordingId, speaker, name, isSelf = isSelf, decision = VoiceMatcher.DECISION_AUTO, saved = true, still = { allowed(entry) })
        } != null

    /**
     * Direct recording on the add-someone / my-voice sheets: embeds only the voiced frames of [samples] (16 kHz mono).
     * Returns null on success, else a short reason.
     */
    suspend fun enrollRecorded(rawName: String, samples: FloatArray, count: Int, isSelf: Boolean): String? = lock.withLock {
        withContext(Dispatchers.Default) {
            val name = VoiceStore.cleanName(rawName)
            val voiced = VoiceLearnRules.voiced(samples, count)
            if (voiced.size * 1000L / 16_000 < VoiceLearnRules.MIN_SPEECH_MS) return@withContext "말소리가 충분하지 않아요. 조금 더 길게 말해 주세요"
            val settings = graph.settings.current()
            // Stored while off, it would be erased at the next start.
            if (!settings.voiceIdEnabled) return@withContext OFF
            val spec = VoiceModels.byId(settings.voiceModelId) ?: VoiceModels.default
            val file = graph.voiceModels.modelFile(spec)
            if (!graph.voiceModels.prepare(spec) || !file.isFile) return@withContext "음성 모델을 먼저 내려받아 주세요"
            val vector = VoiceEmbedder.open(file.toPath()).use { it.embedSamples(voiced) }
            // Turned off while the voice was computed: nothing is stored.
            graph.voiceStore.book.enroll(name, isSelf, spec.id, vector, VoiceThresholds.CHANNEL_MIC, voiced.size * 1000L / 16_000)
                ?: return@withContext OFF
            null
        }
    }

    /** Turns the feature off and erases every fingerprint, after a running enrollment. The result is announced. */
    fun turnOffInBackground(): Job = scope.launch {
        val done = lock.withLock { VoiceErase.turnOff(graph.voiceStore::eraseAll) { on -> if (on) graph.settings.turnVoiceOn(agreed = false) else graph.settings.turnVoiceOff() } }
        announce(if (done) TURNED_OFF else TURN_OFF_FAILED)
    }

    /**
     * The user agreed on the consent screen (ui/voice/VoiceConsent.kt), the only caller. Waits for a running erase, so that
     * it never touches what is stored after the switch is on. Then the model is installed; leaving the screen stops nothing.
     */
    fun turnOnInBackground(): Job = scope.launch {
        // The running enrollment or erase takes seconds, and the switch shows nothing meanwhile.
        if (lock.isLocked) _events.tryEmit(VoiceMessage(TURNING_ON))
        attemptVoice(VoiceFail.DB) { lock.withLock { graph.settings.turnVoiceOn(agreed = true) } } ?: return@launch announce(TURN_ON_FAILED)
        attemptVoice(VoiceFail.DB) {
            val spec = spec()
            if (graph.voiceModels.prepare(spec)) learnPendingInBackground() else graph.voiceModels.install(spec)
        }
    }

    /** App start and the end of a restore: see [VoiceErase.eraseLeftovers]. */
    fun eraseLeftoversInBackground(): Job = scope.launch {
        lock.withLock { graph.voiceStore.eraseLeftovers { graph.settings.voiceTurnedOff() } }
    }

    /** Recent speakers that can be enrolled with one tap (add-someone screen). */
    suspend fun unregisteredSpeakers(limit: Int = 12): List<VoiceLearnRules.Unregistered> = withContext(Dispatchers.IO) {
        val profiles = attemptVoice(VoiceFail.DB) { graph.voiceStore.profiles() }.orEmpty()
        val self = profiles.filter { it.isSelf }
        val inputs = attemptVoice(VoiceFail.DB) { graph.db.recordings().recentDiarized(RECENT_RECORDINGS) }.orEmpty().map { rec ->
            val effective = effectiveOf(rec.id, rec)
            val utterances = effective.map(::utterance)
            val ids = utterances.mapNotNull { it.speaker }.distinct()
            val aliasBy = attemptVoice(VoiceFail.DB) { graph.db.speakerAliases().list(rec.id) }.orEmpty().associateBy { it.speaker }
            val voiceBy = attemptVoice(VoiceFail.DB) { graph.voiceStore.speakerVoices(rec.id) }.orEmpty().associateBy { it.speaker }
            VoiceLearnRules.RecordingInput(
                recordingId = rec.id,
                title = rec.title ?: rec.displayName,
                recordedMs = rec.recordedAtMs ?: (rec.dateAddedSec * 1000),
                audioAvailable = audioAvailable(rec),
                counterpart = rec.counterpart,
                utterances = utterances,
                speakers = ids.map { sp ->
                    VoiceLearnRules.SpeakerState(sp, aliasBy[sp]?.alias.orEmpty(), aliasBy[sp]?.profileId, voiceBy[sp]?.decision, voiceBy[sp]?.matchedProfileId)
                },
                labels = SpeakerLabels.defaults(EffectiveTranscript.ids(effective), aliasBy.mapValues { it.value.alias }),
            )
        }
        VoiceLearnRules.unregistered(inputs, self.map { it.id }.toSet(), self.map { it.name }.toSet() + SELF_NAME, limit)
    }

    /** [VoiceMessage.Action.DOWNLOAD]: the model of the selected kind, in the background. */
    fun installModel() {
        scope.launch { graph.voiceModels.install(VoiceModels.byId(graph.settings.current().voiceModelId) ?: VoiceModels.default) }
    }

    fun announce(message: String) { _events.tryEmit(VoiceMessage(message)) }

    private suspend fun extract(
        rec: RecordingEntity, speaker: String, spans: VoiceLearnRules.Spans, spec: VoiceModelSpec,
    ): SpeakerVoiceEntity? {
        val file = graph.voiceModels.modelFile(spec)
        if (!file.isFile) return null
        val vectors = mutableListOf<FloatArray>()
        var channel = VoiceThresholds.CHANNEL_MIC
        VoiceEmbedder.open(file.toPath()).use { embedder ->
            if (embedder.sampleRate != VoiceEmbedder.SAMPLE_RATE) return null
            for (span in spans.spans) {
                val clip = attemptVoice(VoiceFail.DECODE) { graph.voiceAudio.extract(rec.mediaUri, span.startMs, span.endMs, rec.source) } ?: continue
                channel = clip.channel
                vectors += VoiceMath.l2Normalize(attemptVoice(VoiceFail.EMBED) { embedder.embedSamples(clip.samples) } ?: continue)
            }
        }
        if (vectors.isEmpty()) return null
        val consistency = VoiceMath.meanPairwiseCosine(vectors)
        return SpeakerVoiceEntity(
            recordingId = rec.id,
            speaker = speaker,
            modelId = spec.id,
            vector = VoiceStore.encodeVector(VoiceMath.meanNormalized(vectors)),
            channel = channel,
            speechMs = spans.totalMs,
            consistency = consistency,
            decision = if (consistency < VoiceThresholds.CONSISTENCY_MIN) VoiceMatcher.DECISION_UNRELIABLE else VoiceMatcher.DECISION_NONE,
        )
    }

    /** [VoiceStatus] of every speaker of [rec]. */
    suspend fun facts(
        rec: RecordingEntity, effective: List<EffectiveUtterance>, s: AppSettings, aliases: List<SpeakerAliasEntity>, voices: List<SpeakerVoiceEntity>,
        profiles: List<VoiceProfileEntity>, working: Set<Key>, failed: Map<Key, VoiceLearnRules.Plan>,
    ): Map<String, VoiceStatus.Facts> = withContext(Dispatchers.IO) {
        val spec = VoiceModels.byId(s.voiceModelId) ?: VoiceModels.default
        val ready = graph.voiceModels.isReady(spec)
        val audio = audioAvailable(rec)
        val waiting = attemptVoice(VoiceFail.DB) { graph.settings.voicePending() }.orEmpty().filter { it.recordingId == rec.id }
        val known = profiles.map { it.id }.toSet()
        val utterances = effective.map(::utterance)
        utterances.mapNotNull { it.speaker }.distinct().associateWith { sp ->
            val alias = aliases.firstOrNull { it.speaker == sp }
            val key = Key(rec.id, sp)
            VoiceStatus.Facts(
                enabled = s.voiceIdEnabled, modelReady = ready,
                plan = VoiceLearnRules.plan(
                    "이름", "", enabled = true, modelReady = true, voices.firstOrNull { it.speaker == sp && it.modelId == spec.id }?.decision,
                    audio, VoiceLearnRules.spansFor(utterances, sp).totalMs,
                ),
                name = alias?.alias.orEmpty(), origin = alias?.origin, linked = alias?.profileId in known,
                working = key in working, waiting = waiting.any { it.speaker == sp && VoicePending.isFor(it, alias?.alias.orEmpty()) }, failed = failed[key],
            )
        }
    }

    private fun transcriptOf(rec: RecordingEntity): Transcript? =
        rec.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }

    /** Effective (user-corrected) utterances of a recording. */
    suspend fun utterancesOf(recordingId: Long, rec: RecordingEntity): List<VoiceLearnRules.Utterance> = effectiveOf(recordingId, rec).map(::utterance)

    private suspend fun effectiveOf(recordingId: Long, rec: RecordingEntity): List<EffectiveUtterance> {
        val transcript = transcriptOf(rec)?.takeIf { it.words.isNotEmpty() } ?: return emptyList()
        return EffectiveTranscript.build(transcript, attemptVoice(VoiceFail.DB) { graph.db.transcriptEdits().list(recordingId) }.orEmpty())
    }

    private fun utterance(u: EffectiveUtterance) = VoiceLearnRules.Utterance(u.speaker, u.startMs, u.endMs)

    /** The original audio is still readable (not a restored placeholder, file not deleted, permission kept). */
    fun audioAvailable(rec: RecordingEntity): Boolean {
        if (RestoredAudio.isPlaceholder(rec.mediaUri)) return false
        return runCatching {
            graph.appContext.contentResolver.openFileDescriptor(android.net.Uri.parse(rec.mediaUri), "r")?.use { true } ?: false
        }.getOrDefault(false)
    }

    companion object {
        const val SELF_NAME = "나"
        const val OFF = "음성 지문이 꺼져 있어요. ‘이름 자동 표시’를 먼저 켜 주세요"
        const val TURNED_OFF = "음성 지문을 끄고 이 기기에서 지웠습니다"
        const val TURNING_ON = "앞선 목소리 작업이 끝나면 음성 지문을 켭니다"
        const val TURN_ON_FAILED = "음성 지문을 켜지 못했습니다. 다시 시도해 주세요"
        const val TURN_OFF_FAILED = "음성 지문을 지우지 못했습니다. 아직 꺼지지 않았으니 다시 시도해 주세요"
        private const val RECENT_RECORDINGS = 20
    }
}

package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.backup.RestoredAudio
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SpeakerVoiceEntity
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Zero-friction voice learning (one place for every entry point): naming a speaker in a recording remembers that
 * speaker's voice in the background; the call chip and the add-someone screen use the same path.
 *
 * Profiles are created only here, by user actions (a typed or tapped name), never from AI guesses. A very sure automatic
 * match may add a sample to an existing profile ([VoiceAutoLearn]). Audio is decoded in memory only. Every failure is
 * told in the words of [VoiceMessages].
 */
class VoiceLearner(private val graph: AppGraph, private val scope: CoroutineScope) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private val _events = MutableSharedFlow<VoiceMessage>(extraBufferCapacity = 8)

    /** User-visible results ("○○ 목소리를 기억했어요"), shown as a snackbar by the app shell. */
    val events: SharedFlow<VoiceMessage> = _events.asSharedFlow()

    /** What a saved name waits for until its voice is learned. */
    enum class Waits { MODEL, DOWNLOAD, RESTORE }

    data class Outcome(val plan: VoiceLearnRules.Plan, val learned: Boolean, val name: String, val waits: Waits? = null)

    /** Saves the names right away and remembers the voices in the background (rename, speaker sheet, swap). */
    fun renameInBackground(recordingId: Long, names: Map<String, String>): Job = scope.launch {
        val there = speakersOf(recordingId)
        val saved = names.filterKeys { it in there }.mapValues { (speaker, raw) -> saveName(recordingId, speaker, raw) }
        val gone = (names - there).values.map(::gone)
        VoiceMessages.forOutcomes(saved.map { (speaker, name) -> learn(recordingId, speaker, name) } + gone).forEach { tell(it) }
    }

    /** "어느 쪽이 나인가요?": me, and the other one when [otherName] is given. Both names are saved before either voice is learned. */
    fun registerPairInBackground(recordingId: Long, me: String, other: String, otherName: String): Job = scope.launch {
        if (!speakersOf(recordingId).containsAll(listOf(me, other))) return@launch VoiceMessages.forOutcomes(listOf(gone(SELF_NAME))).forEach { tell(it) }
        saveName(recordingId, me, SELF_NAME)
        val name = VoiceStore.cleanName(otherName).takeIf { it.isNotBlank() }?.let { saveName(recordingId, other, it) }
        val outcomes = listOfNotNull(learn(recordingId, me, SELF_NAME, isSelf = true), name?.let { learn(recordingId, other, it) })
        VoiceMessages.forOutcomes(outcomes).forEach { tell(it) }
    }

    /**
     * That fingerprints are off is told once; from then on the line in the speaker sheet says it. Asking for a voice to be
     * registered (not only a name saved) is always answered: see [registerSelf].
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
        val outcome = if (speaker !in speakersOf(recordingId)) gone(rawName) else learn(recordingId, speaker, saveName(recordingId, speaker, rawName))
        if (announce) VoiceMessages.forOutcome(outcome)?.let { tell(it) }
        return outcome
    }

    /** "내 목소리로 등록" on a speaker of a recording. */
    suspend fun registerSelf(recordingId: Long, speaker: String) {
        if (speaker !in speakersOf(recordingId)) { VoiceMessages.forOutcome(gone(SELF_NAME))?.let(_events::tryEmit); return }
        graph.voiceStore.book.named(recordingId, speaker, SELF_NAME) { graph.recordings.setAlias(recordingId, speaker, SELF_NAME) }
        val outcome = learn(recordingId, speaker, SELF_NAME, isSelf = true)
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
        graph.voiceStore.book.named(recordingId, speaker, name) { graph.recordings.setAlias(recordingId, speaker, name) }
        val prevProfile = previous?.profileId
        if (prevProfile != null) {
            val p = attemptVoice(VoiceFail.DB) { graph.voiceStore.profile(prevProfile) }
            if (p == null || p.name != name) attemptVoice(VoiceFail.DB) { graph.voiceStore.forgetSpeakerSample(prevProfile, recordingId, speaker) }
        }
        return name
    }

    /** Enroll [speaker]'s voice as [name] (the alias is linked to the profile on success). */
    suspend fun learn(recordingId: Long, speaker: String, name: String, isSelf: Boolean = false): Outcome = lock.withLock {
        withContext(Dispatchers.IO) {
            val o = learnLocked(recordingId, speaker, name, isSelf)
            val waits = when (o.plan) {
                VoiceLearnRules.Plan.SKIP_MODEL_MISSING -> if (graph.voiceModels.installing(spec())) Waits.DOWNLOAD else Waits.MODEL
                VoiceLearnRules.Plan.SKIP_RESTORING -> Waits.RESTORE
                else -> null
            }
            if (waits == null || !postpone(recordingId, speaker, isSelf)) o else o.copy(waits = waits)
        }
    }

    private suspend fun spec(): VoiceModelSpec = VoiceModels.byId(graph.settings.current().voiceModelId) ?: VoiceModels.default

    /** Remembers which speaker to learn later (never the name). False: fingerprints are off, or there is no transcript. */
    private suspend fun postpone(recordingId: Long, speaker: String, isSelf: Boolean): Boolean {
        val t = attemptVoice(VoiceFail.DB) { graph.recordings.get(recordingId) }?.let(::transcriptOf) ?: return false
        return attemptVoice(VoiceFail.DB) { graph.settings.addVoicePending(PendingVoice(recordingId, speaker, VoicePending.key(t), isSelf)) } == true
    }

    /**
     * Learns the voices of names saved before the model was there: after an installation, at the app start, after a restore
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
        override suspend fun all() = graph.settings.voicePending()
        override suspend fun change(p: PendingVoice, to: PendingVoice?) { graph.settings.changeVoicePending(p, to) }
        override suspend fun now(p: PendingVoice) = nowOf(p)
        override suspend fun learn(p: PendingVoice, name: String, isSelf: Boolean) = learnLocked(p.recordingId, p.speaker, name, isSelf)
    }

    private suspend fun nowOf(p: PendingVoice): VoicePending.Now {
        val rec = graph.recordings.get(p.recordingId) ?: return VoicePending.Now(exists = false)
        val alias = graph.db.speakerAliases().list(p.recordingId).firstOrNull { it.speaker == p.speaker }
        return VoicePending.Now(
            exists = true, deleted = rec.deletedAtMs != null, key = transcriptOf(rec)?.let(VoicePending::key), alias = alias,
            profileName = alias?.profileId?.let { graph.voiceStore.profile(it)?.name },
        )
    }

    private suspend fun learnLocked(recordingId: Long, speaker: String, name: String, isSelf: Boolean): Outcome {
        val settings = graph.settings.current()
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
                    attemptVoice(VoiceFail.DB) { graph.voiceStore.saveSpeakerVoice(entity) }
                    entity.decision
                }
            },
            register = { register(recordingId, speaker, name, isSelf) },
        )
        // Turned off while this ran: nothing was stored, and that is the reason to tell.
        val off = !result.learned && plan != VoiceLearnRules.Plan.SKIP_DISABLED && VoiceMessages.forPlan(result.plan) != null &&
            !graph.settings.current().voiceIdEnabled
        return Outcome(if (off) VoiceLearnRules.Plan.SKIP_DISABLED else result.plan, result.learned, name)
    }

    private suspend fun register(recordingId: Long, speaker: String, name: String, isSelf: Boolean): Boolean =
        attemptVoice(VoiceFail.DB) {
            graph.voiceStore.book.register(recordingId, speaker, name, isSelf = isSelf, decision = VoiceMatcher.DECISION_AUTO, saved = true)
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

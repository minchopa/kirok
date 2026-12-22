package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.backup.RestoredAudio
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SpeakerVoiceEntity
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import kotlinx.coroutines.CancellationException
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
 * Profiles still grow only from user actions (a typed or tapped name), never from AI guesses or automatic matches.
 * Audio is decoded in memory only. Failures are silent no-ops for renames; explicit actions get a message.
 */
class VoiceLearner(private val graph: AppGraph, private val scope: CoroutineScope) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** User-visible results ("○○ 목소리를 기억했어요"), shown as a snackbar by the app shell. */
    val events: SharedFlow<String> = _events.asSharedFlow()

    data class Outcome(val plan: VoiceLearnRules.Plan, val learned: Boolean, val name: String)

    /** Save the name right away and remember the voice in the background (rename, speaker sheet, swap). */
    fun renameInBackground(recordingId: Long, speaker: String, rawName: String): Job =
        scope.launch { nameAndLearn(recordingId, speaker, rawName) }

    /**
     * Name [speaker] of [recordingId] as [rawName] (origin user), un-learn the clip from a previously linked profile
     * with another name, then enroll this speaker's voice under the new name when possible.
     */
    suspend fun nameAndLearn(recordingId: Long, speaker: String, rawName: String, announce: Boolean = true): Outcome {
        val name = VoiceStore.cleanName(rawName)
        val previous = attempt { graph.db.speakerAliases().list(recordingId).firstOrNull { it.speaker == speaker } }
        graph.recordings.setAlias(recordingId, speaker, name)
        val prevProfile = previous?.profileId
        if (prevProfile != null) {
            val p = attempt { graph.voiceStore.profile(prevProfile) }
            if (p == null || p.name != name) attempt { graph.voiceStore.forgetSpeakerSample(prevProfile, recordingId, speaker) }
        }
        val outcome = learn(recordingId, speaker, name)
        if (outcome.learned && announce) _events.tryEmit("$name 목소리를 기억했어요")
        return outcome
    }

    /** Enroll [speaker]'s voice as [name] (the alias is linked to the profile on success). */
    suspend fun learn(recordingId: Long, speaker: String, name: String, isSelf: Boolean = false): Outcome = lock.withLock {
        withContext(Dispatchers.IO) { learnLocked(recordingId, speaker, name, isSelf) }
    }

    private suspend fun learnLocked(recordingId: Long, speaker: String, name: String, isSelf: Boolean): Outcome {
        val settings = graph.settings.current()
        val spec = VoiceModels.byId(settings.voiceModelId) ?: VoiceModels.default
        val rec = attempt { graph.recordings.get(recordingId) }
            ?: return Outcome(VoiceLearnRules.Plan.SKIP_NO_AUDIO, false, name)
        val utterances = utterancesOf(recordingId, rec)
        val stored = attempt { graph.voiceStore.speakerVoice(recordingId, speaker) }?.takeIf { it.modelId == spec.id }
        val spans = VoiceLearnRules.spansFor(utterances, speaker)
        val plan = VoiceLearnRules.plan(
            name = name,
            defaultLabel = SpeakerLabels.display(speaker),
            enabled = settings.voiceIdEnabled && !settings.restoreInProgress,
            modelReady = graph.voiceModels.isReady(spec),
            storedDecision = stored?.decision,
            audioAvailable = audioAvailable(rec),
            usableSpeechMs = spans.totalMs,
        )
        val learned = when (plan) {
            VoiceLearnRules.Plan.USE_STORED -> register(recordingId, speaker, name, isSelf)
            VoiceLearnRules.Plan.EXTRACT -> {
                val entity = attempt { extract(rec, speaker, spans, spec) }
                if (entity == null) false
                else {
                    attempt { graph.voiceStore.saveSpeakerVoice(entity) }
                    entity.decision != VoiceMatcher.DECISION_UNRELIABLE && register(recordingId, speaker, name, isSelf)
                }
            }
            else -> false
        }
        return Outcome(plan, learned, name)
    }

    private suspend fun register(recordingId: Long, speaker: String, name: String, isSelf: Boolean): Boolean =
        attempt {
            graph.voiceStore.registerSpeakerVoice(recordingId, speaker, name, isSelf = isSelf, decision = VoiceMatcher.DECISION_AUTO)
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
            if (!graph.voiceModels.isReady(spec) || !file.isFile) return@withContext "음성 모델을 먼저 내려받아 주세요"
            val vector = VoiceEmbedder.open(file.toPath()).use { it.embedSamples(voiced) }
            val profileId = graph.voiceStore.ensureProfile(name, isSelf = isSelf)
            graph.voiceStore.addSample(profileId, spec.id, vector, VoiceThresholds.CHANNEL_MIC, voiced.size * 1000L / 16_000)
            null
        }
    }

    /** Turns the feature off and erases every fingerprint, after a running enrollment. The result is announced. */
    fun turnOffInBackground(before: suspend () -> Unit = {}): Job = scope.launch {
        before()
        val done = lock.withLock { VoiceErase.turnOff(graph.voiceStore::eraseAll) { graph.settings.setVoiceIdEnabled(it) } }
        announce(if (done) TURNED_OFF else TURN_OFF_FAILED)
    }

    /** Waits for a running erase, so that it never touches what is stored after the switch is on. */
    suspend fun turnOn() = lock.withLock { graph.settings.setVoiceIdEnabled(true) }

    /** App start and the end of a restore: see [VoiceErase.eraseLeftovers]. */
    fun eraseLeftoversInBackground(): Job = scope.launch {
        lock.withLock { graph.voiceStore.eraseLeftovers { graph.settings.voiceTurnedOff() } }
    }

    /** Recent speakers that can be enrolled with one tap (add-someone screen). */
    suspend fun unregisteredSpeakers(limit: Int = 12): List<VoiceLearnRules.Unregistered> = withContext(Dispatchers.IO) {
        val profiles = attempt { graph.voiceStore.profiles() }.orEmpty()
        val self = profiles.filter { it.isSelf }
        val inputs = attempt { graph.db.recordings().recentDiarized(RECENT_RECORDINGS) }.orEmpty().map { rec ->
            val utterances = utterancesOf(rec.id, rec)
            val ids = utterances.mapNotNull { it.speaker }.distinct()
            val aliasBy = attempt { graph.db.speakerAliases().list(rec.id) }.orEmpty().associateBy { it.speaker }
            val voiceBy = attempt { graph.voiceStore.speakerVoices(rec.id) }.orEmpty().associateBy { it.speaker }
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
                labels = SpeakerLabels.names(ids, emptyMap()),
            )
        }
        VoiceLearnRules.unregistered(inputs, self.map { it.id }.toSet(), self.map { it.name }.toSet() + SELF_NAME, limit)
    }

    fun announce(message: String) { _events.tryEmit(message) }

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
                val clip = attempt { graph.voiceAudio.extract(rec.mediaUri, span.startMs, span.endMs, rec.source) } ?: continue
                channel = clip.channel
                vectors += VoiceMath.l2Normalize(attempt { embedder.embedSamples(clip.samples) } ?: continue)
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

    /** Effective (user-corrected) utterances of a recording. */
    suspend fun utterancesOf(recordingId: Long, rec: RecordingEntity): List<VoiceLearnRules.Utterance> {
        val transcript = rec.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
            ?: return emptyList()
        val edits = attempt { graph.db.transcriptEdits().list(recordingId) }.orEmpty()
        val effective = EffectiveTranscript.build(transcript, edits).associateBy { it.wordStart }
        return transcript.utterances().map { u ->
            VoiceLearnRules.Utterance(effective[u.wordStart]?.speaker ?: u.speaker, u.startMs, u.endMs)
        }
    }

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
        const val TURN_OFF_FAILED = "음성 지문을 지우지 못했습니다. 아직 꺼지지 않았으니 다시 시도해 주세요"
        private const val RECENT_RECORDINGS = 20
    }

    private suspend inline fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
}

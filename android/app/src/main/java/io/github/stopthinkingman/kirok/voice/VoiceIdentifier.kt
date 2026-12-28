package io.github.stopthinkingman.kirok.voice

import android.os.SystemClock
import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SpeakerVoiceEntity
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Post-transcription voice identification pipeline (VOICE_FINGERPRINT_PLAN §2): effective transcript → segment picker
 * → per-segment PCM extraction in memory → fbank + ONNX embedding → consistency check → persist `speaker_voice` speaker
 * by speaker ([VoiceScan]) → cosine match of what was computed, apply automatic `origin='voice'` aliases and add the surest ones as samples ([VoiceAutoLearn]). Every
 * failure is a no-op that leaves a reason code ([VoiceDiag]) and never blocks the
 * transcription/summary flow.
 */
class VoiceIdentifier(private val graph: AppGraph) {
    private val json = Json { ignoreUnknownKeys = true }

    /** What is not computed within [LIMIT_MS] is left out; the user can still name those speakers. */
    suspend fun run(recordingId: Long) {
        val until = SystemClock.elapsedRealtime() + LIMIT_MS
        // Read before the switch: turned off and on again while this runs, nothing of it is stored.
        val offCount = graph.settings.voiceOffCount()
        val still: suspend () -> Boolean = { graph.settings.voiceOffCount() == offCount }
        val settings = graph.settings.current()
        if (!settings.voiceIdEnabled || settings.restoreInProgress) return
        val rec = graph.recordings.get(recordingId) ?: return
        if (rec.deletedAtMs != null || !rec.diarized) return
        val transcript = rec.transcriptJson?.let {
            runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull()
        } ?: return
        val edits = graph.db.transcriptEdits().list(recordingId)
        val effective = EffectiveTranscript.build(transcript, edits).associateBy { it.wordStart }
        val inputs = transcript.utterances().mapNotNull { u ->
            val speaker = effective[u.wordStart]?.speaker ?: u.speaker
            if (speaker.isNullOrBlank() || u.endMs <= u.startMs) null
            else SegmentPicker.Utterance(speaker, u.startMs, u.endMs)
        }
        val picked = SegmentPicker.pick(inputs).picked
        if (picked.isEmpty()) return VoiceDiag.note(VoiceFail.TOO_SHORT)
        val spec = VoiceModels.byId(settings.voiceModelId) ?: VoiceModels.default
        val modelFile = graph.voiceModels.modelFile(spec)
        if (!graph.voiceModels.prepare(spec) || !modelFile.isFile) return
        val voices = LinkedHashMap<String, SpeakerVoiceEntity>()
        val compared = HashMap<String, Int>()
        val embedder = attemptVoice(VoiceFail.EMBED) { VoiceEmbedder.open(modelFile.toPath()) } ?: return
        try {
            val complete = embedder.use {
                if (embedder.sampleRate != VoiceEmbedder.SAMPLE_RATE) return
                VoiceScan.run(
                    picked,
                    inTime = { SystemClock.elapsedRealtime() < until },
                    piece = { span ->
                        attemptVoice(VoiceFail.DECODE) { graph.voiceAudio.extract(rec.mediaUri, span.startMs, span.endMs, rec.source) }?.let { clip ->
                            attemptVoice(VoiceFail.EMBED) { embedder.embedSamples(clip.samples) }?.let { VoiceScan.Piece(it, clip.channel) }
                        }
                    },
                ) { speaker, v ->
                    val unreliable = v.consistency < VoiceThresholds.CONSISTENCY_MIN
                    if (unreliable) VoiceDiag.note(VoiceFail.INCONSISTENT)
                    val entity = SpeakerVoiceEntity(
                        recordingId = recordingId, speaker = speaker, modelId = spec.id, vector = VoiceStore.encodeVector(v.vector),
                        channel = v.channel, speechMs = v.speechMs, consistency = v.consistency,
                        decision = if (unreliable) VoiceMatcher.DECISION_UNRELIABLE else VoiceMatcher.DECISION_NONE,
                        createdAtMs = System.currentTimeMillis(),
                    )
                    voices[speaker] = entity
                    compared[speaker] = v.segments
                    // Stored at once: whatever ends this run later, the voice is there when the user names the speaker.
                    save(entity, still)
                }
            }
            if (!complete) VoiceDiag.note(VoiceFail.TIMEOUT)
        } finally {
            // Also when the worker is stopped: what was computed gets its names. Only the database is left to do.
            if (voices.isNotEmpty()) withContext(NonCancellable) { match(rec, edits, spec, voices, compared, still) }
        }
    }

    /** A restore may have begun meanwhile; it does not wait for us. */
    private suspend fun save(entity: SpeakerVoiceEntity, still: suspend () -> Boolean) {
        if (!graph.settings.current().restoreInProgress) attemptVoice(VoiceFail.DB) { graph.voiceStore.saveSpeakerVoice(entity, still) }
    }

    private suspend fun match(
        rec: RecordingEntity, edits: List<TranscriptEditEntity>, spec: VoiceModelSpec, voices: Map<String, SpeakerVoiceEntity>, compared: Map<String, Int>,
        still: suspend () -> Boolean,
    ) {
        if (graph.settings.current().restoreInProgress) return
        val profiles = attemptVoice(VoiceFail.DB) { graph.voiceStore.profilesForModel(spec.id) } ?: return
        val aliases = attemptVoice(VoiceFail.DB) { graph.db.speakerAliases().list(rec.id) }.orEmpty().associateBy { it.speaker }
        val matches = voices.mapValues { (speaker, v) ->
            if (v.decision == VoiceMatcher.DECISION_UNRELIABLE) return@mapValues VoiceMatcher.Match(null, null, null, null, VoiceMatcher.DECISION_UNRELIABLE, false)
            val m = VoiceMatcher.match(VoiceStore.decodeVector(v.vector, v.vector.size / 4), spec.id, v.channel, profiles)
            if (m.found() && aliases[speaker]?.byUser == true) m.copy(profileId = null, profileName = null, score = null, decision = VoiceMatcher.DECISION_NONE) else m
        }
        // Same profile auto-confirmed for two speakers: higher score keeps AUTO, the other becomes CANDIDATE.
        for ((speaker, m) in VoiceMatcher.resolveRecording(matches)) {
            // Stored as NONE or UNRELIABLE already.
            if (!m.found()) continue
            save(voices.getValue(speaker).copy(matchedProfileId = m.profileId, score = m.score, decision = m.decision), still)
            val profileId = m.profileId ?: continue
            if (m.decision != VoiceMatcher.DECISION_AUTO || aliases[speaker]?.origin == "user") continue
            attemptVoice(VoiceFail.DB) {
                graph.voiceStore.applyVoiceAlias(rec.id, speaker, profileId, still)
                graph.voiceStore.book.learnAuto(rec.id, speaker, profileId, compared[speaker] ?: 0) {
                    still() && graph.recordings.get(rec.id)?.transcriptJson == rec.transcriptJson && graph.db.transcriptEdits().list(rec.id) == edits
                }
            }
        }
    }

    private fun VoiceMatcher.Match.found() = decision == VoiceMatcher.DECISION_AUTO || decision == VoiceMatcher.DECISION_CANDIDATE

    companion object {
        /** The summary waits for this long at most. */
        const val LIMIT_MS = 30_000L
    }
}

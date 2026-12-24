package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.db.SpeakerVoiceEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import kotlinx.serialization.json.Json

/**
 * Post-transcription voice identification pipeline (VOICE_FINGERPRINT_PLAN §2): effective transcript → segment picker
 * → per-segment PCM extraction in memory → fbank + ONNX embedding → consistency check → cosine match → persist
 * `speaker_voice`, apply automatic `origin='voice'` aliases and add the surest ones as samples ([VoiceAutoLearn]). Every
 * failure is a no-op that leaves a reason code ([VoiceDiag]) and never blocks the
 * transcription/summary flow.
 */
class VoiceIdentifier(private val graph: AppGraph) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun run(recordingId: Long) {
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
        val profiles = attemptVoice(VoiceFail.DB) { graph.voiceStore.profilesForModel(spec.id) } ?: return
        val existingAliases = attemptVoice(VoiceFail.DB) { graph.db.speakerAliases().list(recordingId) }.orEmpty().associateBy { it.speaker }

        val vectors = LinkedHashMap<String, SpeakerVoiceEntity>()
        val matches = LinkedHashMap<String, VoiceMatcher.Match>()
        val compared = HashMap<String, Int>()
        val embedder = attemptVoice(VoiceFail.EMBED) { VoiceEmbedder.open(modelFile.toPath()) } ?: return
        embedder.use {
            if (embedder.sampleRate != VoiceEmbedder.SAMPLE_RATE) return
            for (speaker in picked) {
                val segmentVectors = mutableListOf<FloatArray>()
                var channel = VoiceThresholds.CHANNEL_MIC
                var usedMs = 0L
                for (span in speaker.spans) {
                    val clip = attemptVoice(VoiceFail.DECODE) { graph.voiceAudio.extract(rec.mediaUri, span.startMs, span.endMs, rec.source) } ?: continue
                    channel = clip.channel
                    val embedding = attemptVoice(VoiceFail.EMBED) { embedder.embedSamples(clip.samples) } ?: continue
                    segmentVectors += VoiceMath.l2Normalize(embedding)
                    usedMs += span.endMs - span.startMs
                }
                if (segmentVectors.isEmpty()) continue
                compared[speaker.speaker] = segmentVectors.size
                val consistency = VoiceMath.meanPairwiseCosine(segmentVectors)
                val vector = VoiceMath.meanNormalized(segmentVectors)
                if (consistency < VoiceThresholds.CONSISTENCY_MIN) {
                    VoiceDiag.note(VoiceFail.INCONSISTENT)
                    matches[speaker.speaker] = VoiceMatcher.Match(
                        null, null, null, null, VoiceMatcher.DECISION_UNRELIABLE, false,
                    )
                    vectors[speaker.speaker] = SpeakerVoiceEntity(
                        recordingId = recordingId,
                        speaker = speaker.speaker,
                        modelId = spec.id,
                        vector = VoiceStore.encodeVector(vector),
                        channel = channel,
                        speechMs = usedMs,
                        consistency = consistency,
                        matchedProfileId = null,
                        score = null,
                        decision = VoiceMatcher.DECISION_UNRELIABLE,
                    )
                    continue
                }
                val match = VoiceMatcher.match(vector, spec.id, channel, profiles)
                val suppressed = (match.decision == VoiceMatcher.DECISION_AUTO || match.decision == VoiceMatcher.DECISION_CANDIDATE) &&
                    existingAliases[speaker.speaker]?.byUser == true
                val finalMatch = if (suppressed) {
                    match.copy(profileId = null, profileName = null, score = null, decision = VoiceMatcher.DECISION_NONE)
                } else match
                matches[speaker.speaker] = finalMatch
                vectors[speaker.speaker] = SpeakerVoiceEntity(
                    recordingId = recordingId,
                    speaker = speaker.speaker,
                    modelId = spec.id,
                    vector = VoiceStore.encodeVector(vector),
                    channel = channel,
                    speechMs = usedMs,
                    consistency = consistency,
                    matchedProfileId = if (finalMatch.decision == VoiceMatcher.DECISION_AUTO || finalMatch.decision == VoiceMatcher.DECISION_CANDIDATE) finalMatch.profileId else null,
                    score = if (finalMatch.decision == VoiceMatcher.DECISION_AUTO || finalMatch.decision == VoiceMatcher.DECISION_CANDIDATE) finalMatch.score else null,
                    decision = finalMatch.decision,
                )
            }
        }
        // A restore may have begun meanwhile; it does not wait for us.
        if (vectors.isEmpty() || graph.settings.current().restoreInProgress) return

        // Same profile auto-confirmed for two speakers: higher score keeps AUTO, the other becomes CANDIDATE.
        val resolved = VoiceMatcher.resolveRecording(matches)
        for ((speaker, entity) in vectors) {
            val match = resolved[speaker] ?: continue
            val decision = if (entity.decision == VoiceMatcher.DECISION_UNRELIABLE) entity.decision else match.decision
            val profileId = if (decision == VoiceMatcher.DECISION_AUTO || decision == VoiceMatcher.DECISION_CANDIDATE) match.profileId else null
            val score = if (decision == VoiceMatcher.DECISION_AUTO || decision == VoiceMatcher.DECISION_CANDIDATE) match.score else null
            val finalEntity = entity.copy(
                matchedProfileId = profileId,
                score = score,
                decision = decision,
                createdAtMs = System.currentTimeMillis(),
            )
            attemptVoice(VoiceFail.DB) { graph.voiceStore.saveSpeakerVoice(finalEntity) }
            if (decision == VoiceMatcher.DECISION_AUTO && profileId != null && match.profileName != null) {
                val current = existingAliases[speaker]
                if (current == null || current.origin != "user") {
                    attemptVoice(VoiceFail.DB) {
                        graph.voiceStore.applyVoiceAlias(recordingId, speaker, profileId, match.profileName)
                        graph.voiceStore.book.learnAuto(recordingId, speaker, profileId, compared[speaker] ?: 0) {
                            graph.recordings.get(recordingId)?.transcriptJson == rec.transcriptJson &&
                                graph.db.transcriptEdits().list(recordingId) == edits
                        }
                    }
                }
            }
        }
    }
}

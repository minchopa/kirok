package io.github.stopthinkingman.kirok.voice

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity
import io.github.stopthinkingman.kirok.data.db.SpeakerVoiceEntity
import io.github.stopthinkingman.kirok.data.db.VoiceProfileEntity
import io.github.stopthinkingman.kirok.data.db.VoiceSampleEntity
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import kotlinx.coroutines.flow.Flow
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceNameTaken(message: String = "이미 같은 이름의 목소리가 있습니다") : IllegalArgumentException(message)

/**
 * Local voice profile/sample storage. Vectors are stored little-endian float32 blobs; every mutation runs in one
 * Room transaction. Profiles are only created by explicit user actions (alias save / self enrollment / merge).
 */
class VoiceStore(
    private val db: AppDatabase,
    /** The setting, asked again inside the transaction of every automatic write: a run may outlive the switch. */
    private val enabled: suspend () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val index = SearchIndexer(db)
    companion object {
        const val MAX_SAMPLES_PER_PROFILE = 8
        const val MAX_NAME = 30

        fun encodeVector(vector: FloatArray): ByteArray {
            val buf = ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vector) buf.putFloat(v)
            return buf.array()
        }

        fun decodeVector(bytes: ByteArray, dim: Int): FloatArray {
            require(dim >= 0 && bytes.size == dim * 4) { "vector blob size ${bytes.size} does not match dim $dim" }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(dim) { buf.float }
        }

        fun cleanName(raw: String): String = raw.trim().take(MAX_NAME)
    }

    fun observeProfiles(): Flow<List<VoiceProfileEntity>> = db.voiceProfiles().observeAll()
    fun observeSamples(profileId: Long): Flow<List<VoiceSampleEntity>> = db.voiceSamples().observeFor(profileId)
    fun observeSpeakerVoices(recordingId: Long): Flow<List<SpeakerVoiceEntity>> = db.speakerVoices().observe(recordingId)
    suspend fun profiles(): List<VoiceProfileEntity> = db.voiceProfiles().all()
    suspend fun profile(id: Long): VoiceProfileEntity? = db.voiceProfiles().get(id)
    suspend fun samples(profileId: Long): List<VoiceSampleEntity> = db.voiceSamples().listForProfile(profileId)
    suspend fun speakerVoices(recordingId: Long): List<SpeakerVoiceEntity> = db.speakerVoices().list(recordingId)
    suspend fun speakerVoice(recordingId: Long, speaker: String): SpeakerVoiceEntity? = db.speakerVoices().get(recordingId, speaker)

    suspend fun ensureProfile(rawName: String, isSelf: Boolean = false): Long = db.withTransaction {
        val name = cleanName(rawName)
        require(name.isNotBlank()) { "프로필 이름이 비어 있습니다" }
        val now = clock()
        val existing = db.voiceProfiles().byName(name)
        if (existing != null) {
            if (isSelf && !existing.isSelf) db.voiceProfiles().update(existing.copy(isSelf = true, updatedAtMs = now))
            existing.id
        } else {
            db.voiceProfiles().insert(VoiceProfileEntity(name = name, isSelf = isSelf, createdAtMs = now, updatedAtMs = now))
        }
    }

    suspend fun addSample(
        profileId: Long,
        modelId: String,
        vector: FloatArray,
        channel: String,
        speechMs: Long,
    ) = db.withTransaction {
        require(vector.isNotEmpty()) { "empty voice vector" }
        val normalized = VoiceMath.l2Normalize(vector)
        db.voiceProfiles().get(profileId) ?: return@withTransaction
        val now = clock()
        db.voiceSamples().insert(
            VoiceSampleEntity(
                profileId = profileId,
                modelId = modelId,
                dim = normalized.size,
                vector = encodeVector(normalized),
                channel = channel,
                speechMs = speechMs,
                createdAtMs = now,
            ),
        )
        val all = db.voiceSamples().listForProfile(profileId)
        if (all.size > MAX_SAMPLES_PER_PROFILE) {
            all.sortedWith(compareBy<VoiceSampleEntity> { it.createdAtMs }.thenBy { it.id })
                .take(all.size - MAX_SAMPLES_PER_PROFILE)
                .forEach { db.voiceSamples().delete(it.id) }
        }
        db.voiceProfiles().get(profileId)?.let { db.voiceProfiles().update(it.copy(updatedAtMs = now)) }
    }

    suspend fun renameProfile(profileId: Long, rawName: String) = db.withTransaction {
        val name = cleanName(rawName)
        require(name.isNotBlank()) { "프로필 이름이 비어 있습니다" }
        val cur = db.voiceProfiles().get(profileId) ?: return@withTransaction
        val other = db.voiceProfiles().byName(name)
        if (other != null && other.id != profileId) throw VoiceNameTaken()
        val now = clock()
        db.voiceProfiles().update(cur.copy(name = name, updatedAtMs = now))
        val recordingIds = db.speakerAliases().recordingIdsForProfile(profileId)
        db.speakerAliases().renameVoiceAliases(profileId, name)
        if (recordingIds.isNotEmpty()) {
            db.recordings().bumpTranscriptRev(recordingIds, now)
            recordingIds.forEach { index.refresh(it) }
        }
    }

    suspend fun deleteProfile(profileId: Long) = db.withTransaction {
        db.voiceProfiles().get(profileId) ?: return@withTransaction
        db.speakerVoices().undecideFor(profileId)
        db.speakerAliases().clearProfileLinks(profileId)
        db.speakerVoices().clearProfile(profileId)
        db.voiceSamples().deleteForProfile(profileId)
        db.voiceProfiles().delete(profileId)
    }

    suspend fun mergeProfiles(targetId: Long, sourceIds: Collection<Long>) = db.withTransaction {
        val target = db.voiceProfiles().get(targetId) ?: return@withTransaction
        for (sourceId in sourceIds.distinct()) {
            if (sourceId == targetId) continue
            val source = db.voiceProfiles().get(sourceId) ?: continue
            db.voiceSamples().reassign(sourceId, targetId)
            db.speakerAliases().reassignProfile(sourceId, targetId)
            db.speakerVoices().reassignProfile(sourceId, targetId)
            db.voiceProfiles().delete(sourceId)
        }
        val all = db.voiceSamples().listForProfile(targetId)
        if (all.size > MAX_SAMPLES_PER_PROFILE) {
            all.sortedWith(compareBy<VoiceSampleEntity> { it.createdAtMs }.thenBy { it.id })
                .take(all.size - MAX_SAMPLES_PER_PROFILE)
                .forEach { db.voiceSamples().delete(it.id) }
        }
        db.voiceProfiles().update(target.copy(updatedAtMs = clock()))
    }

    suspend fun deleteAll() = db.withTransaction {
        val ids = db.voiceProfiles().all().map { it.id }
        ids.forEach { db.speakerVoices().undecideFor(it) }
        ids.forEach { db.speakerAliases().clearProfileLinks(it) }
        ids.forEach { db.speakerVoices().clearProfile(it) }
        db.voiceSamples().all().forEach { db.voiceSamples().delete(it.id) }
        ids.forEach { db.voiceProfiles().delete(it) }
    }

    /** Unlike [deleteAll] this also drops the embedding kept for every speaker of every recording. */
    suspend fun eraseAll() = db.withTransaction {
        VoiceErase.SQL.forEach { db.openHelper.writableDatabase.execSQL(it) }
    }

    /** [VoiceErase.eraseLeftovers] on this database. */
    suspend fun eraseLeftovers(turnedOff: suspend () -> Boolean): Boolean =
        VoiceErase.eraseLeftovers(RoomBackupSql(db), { block -> db.withTransaction { block() } }, turnedOff)

    suspend fun profilesForModel(modelId: String): List<VoiceMatcher.Profile> {
        val profiles = db.voiceProfiles().all()
        val samples = db.voiceSamples().all().filter { it.modelId == modelId }.groupBy { it.profileId }
        return profiles.map { p ->
            VoiceMatcher.Profile(
                id = p.id,
                name = p.name,
                isSelf = p.isSelf,
                samples = samples[p.id].orEmpty().map { s ->
                    VoiceMatcher.Sample(s.modelId, s.channel, decodeVector(s.vector, s.dim))
                },
            )
        }
    }

    suspend fun saveSpeakerVoice(entity: SpeakerVoiceEntity) = db.withTransaction {
        if (enabled()) db.speakerVoices().upsert(entity)
    }

    suspend fun setSpeakerDecision(recordingId: Long, speaker: String, decision: String) {
        db.speakerVoices().setDecision(recordingId, speaker, decision)
    }

    suspend fun applyVoiceAlias(recordingId: Long, speaker: String, profileId: Long, alias: String) = db.withTransaction {
        if (!enabled() || db.voiceProfiles().get(profileId) == null) return@withTransaction
        val now = clock()
        db.speakerAliases().upsert(SpeakerAliasEntity(recordingId, speaker, alias, "voice", profileId))
        db.recordings().bumpTranscriptRev(listOf(recordingId), now)
        index.refresh(recordingId)
    }

    suspend fun acceptCandidate(recordingId: Long, speaker: String, profileId: Long) = db.withTransaction {
        val profile = db.voiceProfiles().get(profileId) ?: return@withTransaction
        val now = clock()
        db.speakerVoices().setDecision(recordingId, speaker, VoiceMatcher.DECISION_AUTO)
        db.speakerAliases().upsert(SpeakerAliasEntity(recordingId, speaker, profile.name, "voice", profileId))
        db.recordings().bumpTranscriptRev(listOf(recordingId), now)
        index.refresh(recordingId)
    }

    suspend fun rejectCandidate(recordingId: Long, speaker: String) {
        db.speakerVoices().setDecision(recordingId, speaker, VoiceMatcher.DECISION_REJECTED)
    }

    /**
     * User action "이 목소리 기억하기" / "내 목소리로 등록": enrolls the recording's stored speaker vector (if any)
     * into a profile, saves the alias with origin='voice' and links it to the profile.
     * Returns the profile id, or null when no usable speaker voice exists.
     */
    suspend fun registerSpeakerVoice(
        recordingId: Long,
        speaker: String,
        aliasRaw: String,
        isSelf: Boolean = false,
        decision: String? = null,
    ): Long? = db.withTransaction {
        val sv = db.speakerVoices().get(recordingId, speaker) ?: return@withTransaction null
        if (sv.decision == VoiceMatcher.DECISION_UNRELIABLE) return@withTransaction null
        val alias = cleanName(aliasRaw)
        require(alias.isNotBlank()) { "이름이 비어 있습니다" }
        val now = clock()
        val existing = db.voiceProfiles().byName(alias)
        val profileId = if (existing != null) {
            if (isSelf && !existing.isSelf) db.voiceProfiles().update(existing.copy(isSelf = true, updatedAtMs = now))
            existing.id
        } else {
            db.voiceProfiles().insert(VoiceProfileEntity(name = alias, isSelf = isSelf, createdAtMs = now, updatedAtMs = now))
        }
        val vector = decodeVector(sv.vector, sv.dimForVector())
        addSampleInside(profileId, sv.modelId, vector, sv.channel, sv.speechMs, now)
        db.speakerAliases().upsert(SpeakerAliasEntity(recordingId, speaker, alias, "voice", profileId))
        if (decision != null) db.speakerVoices().setDecision(recordingId, speaker, decision)
        db.recordings().bumpTranscriptRev(listOf(recordingId), now)
        index.refresh(recordingId)
        profileId
    }

    private suspend fun addSampleInside(
        profileId: Long, modelId: String, vector: FloatArray, channel: String, speechMs: Long, now: Long,
    ) {
        val normalized = VoiceMath.l2Normalize(vector)
        // Re-saving the same speaker (renaming twice, the chip after a rename) must not stack identical samples.
        val existing = db.voiceSamples().listForProfile(profileId).filter { it.modelId == modelId }
        if (existing.any { VoiceLearnRules.sameSample(decodeVector(it.vector, it.dim), normalized) }) return
        db.voiceSamples().insert(
            VoiceSampleEntity(
                profileId = profileId, modelId = modelId, dim = normalized.size,
                vector = encodeVector(normalized), channel = channel, speechMs = speechMs, createdAtMs = now,
            ),
        )
        val all = db.voiceSamples().listForProfile(profileId)
        if (all.size > MAX_SAMPLES_PER_PROFILE) {
            all.sortedWith(compareBy<VoiceSampleEntity> { it.createdAtMs }.thenBy { it.id })
                .take(all.size - MAX_SAMPLES_PER_PROFILE)
                .forEach { db.voiceSamples().delete(it.id) }
        }
    }

    /**
     * Un-learn: the user renamed a speaker that had been remembered as [profileId]. Removes that speaker's clip from
     * the profile (matched by model and an essentially identical vector) and drops the profile when nothing is left
     * of it (no samples and no linked names).
     */
    suspend fun forgetSpeakerSample(profileId: Long, recordingId: Long, speaker: String) = db.withTransaction {
        val sv = db.speakerVoices().get(recordingId, speaker) ?: return@withTransaction
        val vector = VoiceMath.l2Normalize(decodeVector(sv.vector, sv.dimForVector()))
        db.voiceSamples().listForProfile(profileId)
            .filter { it.modelId == sv.modelId && VoiceLearnRules.sameSample(decodeVector(it.vector, it.dim), vector) }
            .forEach { db.voiceSamples().delete(it.id) }
        // registerSpeakerVoice marks the decision without a matched id, so an unmatched AUTO came from that link too.
        if (sv.matchedProfileId == profileId || (sv.matchedProfileId == null && sv.decision == VoiceMatcher.DECISION_AUTO)) {
            db.speakerVoices().setDecision(recordingId, speaker, VoiceMatcher.DECISION_NONE)
        }
        val profile = db.voiceProfiles().get(profileId) ?: return@withTransaction
        if (!profile.isSelf && db.voiceSamples().listForProfile(profileId).isEmpty() &&
            db.speakerAliases().recordingIdsForProfile(profileId).isEmpty()
        ) db.voiceProfiles().delete(profileId)
    }

    /** SpeakerVoiceEntity has no dim column: derive it from the blob length. */
    private fun SpeakerVoiceEntity.dimForVector(): Int = vector.size / 4
}

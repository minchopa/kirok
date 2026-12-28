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
 * Room transaction. Profiles are only created by explicit user actions (alias save / enrollment); samples are
 * written by [VoiceBook].
 */
class VoiceStore(
    private val db: AppDatabase,
    /** The setting, asked again inside the transaction of every write: a run may outlive the switch. */
    private val enabled: suspend () -> Boolean,
    autoEnabled: suspend () -> Boolean,
    private val pending: suspend () -> List<PendingVoice>,
    private val dropPending: suspend (List<PendingVoice>) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val index = SearchIndexer(db)
    private val sql = RoomBackupSql(db)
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
    /** Speakers of a recording whose voice was added to a profile automatically. */
    fun observeAutoSpeakers(recordingId: Long): Flow<List<String>> = db.voiceSamples().observeAutoSpeakers(recordingId)
    fun observeSpeakerVoices(recordingId: Long): Flow<List<SpeakerVoiceEntity>> = db.speakerVoices().observe(recordingId)
    suspend fun profiles(): List<VoiceProfileEntity> = db.voiceProfiles().all()
    suspend fun profile(id: Long): VoiceProfileEntity? = db.voiceProfiles().get(id)
    suspend fun samples(profileId: Long): List<VoiceSampleEntity> = db.voiceSamples().listForProfile(profileId)
    suspend fun speakerVoices(recordingId: Long): List<SpeakerVoiceEntity> = db.speakerVoices().list(recordingId)
    suspend fun speakerVoice(recordingId: Long, speaker: String): SpeakerVoiceEntity? = db.speakerVoices().get(recordingId, speaker)

    /** Every write of a sample; see [VoiceBook] for the rules. */
    val book = VoiceBook(
        sql, object : VoiceTx { override suspend fun <T> run(block: suspend () -> T): T = db.withTransaction { block() } },
        enabled, autoEnabled, index, clock,
    )

    /**
     * Whoever asked for a voice of [names] before now must not store it any more. Inside the transaction that deletes or
     * renames: a registration is either finished before it, or finds its permission gone.
     */
    private suspend fun revoke(names: Set<String>?) {
        val gone = VoicePending.revoked(pending(), names) { p -> db.speakerAliases().list(p.recordingId).firstOrNull { it.speaker == p.speaker }?.alias }
        if (gone.isNotEmpty()) dropPending(gone)
    }

    suspend fun renameProfile(profileId: Long, rawName: String) = db.withTransaction {
        val name = cleanName(rawName)
        require(name.isNotBlank()) { "프로필 이름이 비어 있습니다" }
        val cur = db.voiceProfiles().get(profileId) ?: return@withTransaction
        val other = db.voiceProfiles().byName(name)
        if (other != null && other.id != profileId) throw VoiceNameTaken()
        if (name != cur.name) revoke(setOf(cur.name, name))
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
        val p = db.voiceProfiles().get(profileId) ?: return@withTransaction
        revoke(setOf(p.name))
        db.speakerAliases().markVoiceDeleted(p.name)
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
            revoke(setOf(source.name))
            db.voiceSamples().reassign(sourceId, targetId)
            db.speakerAliases().reassignProfile(sourceId, targetId)
            db.speakerVoices().reassignProfile(sourceId, targetId)
            db.voiceProfiles().delete(sourceId)
        }
        book.trim(targetId)
        db.voiceProfiles().update(target.copy(updatedAtMs = clock()))
    }

    suspend fun deleteAll() = db.withTransaction {
        revoke(null)
        val all = db.voiceProfiles().all()
        all.forEach { db.speakerAliases().markVoiceDeleted(it.name) }
        val ids = all.map { it.id }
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
        VoiceErase.eraseLeftovers(sql, { block -> db.withTransaction { block() } }, turnedOff)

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

    /** [still]: what computed this may go on storing, asked inside the transaction. */
    suspend fun saveSpeakerVoice(entity: SpeakerVoiceEntity, still: suspend () -> Boolean = { true }) = db.withTransaction {
        if (enabled() && still()) db.speakerVoices().upsert(entity)
    }

    suspend fun setSpeakerDecision(recordingId: Long, speaker: String, decision: String) {
        db.speakerVoices().setDecision(recordingId, speaker, decision)
    }

    /** The name is the one the profile has now: it may have been renamed since the voices were compared. */
    suspend fun applyVoiceAlias(recordingId: Long, speaker: String, profileId: Long, still: suspend () -> Boolean) = db.withTransaction {
        if (!enabled() || !still()) return@withTransaction
        val alias = db.voiceProfiles().get(profileId)?.name ?: return@withTransaction
        // The user may have named the speaker while the voice was computed.
        if (db.speakerAliases().list(recordingId).any { it.speaker == speaker && (it.origin == "user" || it.byUser) }) return@withTransaction
        val now = clock()
        db.speakerAliases().upsert(SpeakerAliasEntity(recordingId, speaker, alias, "voice", profileId, byApp = true))
        db.recordings().bumpTranscriptRev(listOf(recordingId), now)
        index.refresh(recordingId)
    }

    suspend fun rejectCandidate(recordingId: Long, speaker: String) {
        db.speakerVoices().setDecision(recordingId, speaker, VoiceMatcher.DECISION_REJECTED)
    }

    /**
     * Un-learn: the user renamed a speaker that had been remembered as [profileId]. Removes that speaker's clip from
     * the profile (matched by model and an essentially identical vector) and drops the profile when nothing is left
     * of it (no samples and no linked names).
     */
    suspend fun forgetSpeakerSample(profileId: Long, recordingId: Long, speaker: String) = db.withTransaction {
        val sv = db.speakerVoices().get(recordingId, speaker) ?: return@withTransaction
        val vector = VoiceMath.l2Normalize(decodeVector(sv.vector, sv.dimForVector()))
        val same = db.voiceSamples().listForProfile(profileId)
            .filter { it.modelId == sv.modelId && VoiceLearnRules.sameSample(decodeVector(it.vector, it.dim), vector) }
        same.forEach { db.voiceSamples().delete(it.id) }
        if (same.any { it.origin == VoiceSampleEntity.ORIGIN_USER }) book.dropUnfounded(profileId)
        // registerSpeakerVoice marks the decision without a matched id, so an unmatched AUTO came from that link too.
        // One that is not to be used stays so.
        if (sv.decision != VoiceMatcher.DECISION_UNRELIABLE && (sv.matchedProfileId == profileId || (sv.matchedProfileId == null && sv.decision == VoiceMatcher.DECISION_AUTO))) {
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

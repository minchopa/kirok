package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.backup.long
import io.github.stopthinkingman.kirok.data.backup.string
import io.github.stopthinkingman.kirok.data.db.VoiceProfileEntity
import io.github.stopthinkingman.kirok.data.db.VoiceSampleEntity
import io.github.stopthinkingman.kirok.data.search.SearchIndexer

/** One database transaction (Room's in the app, sqlite-jdbc's in tests). */
typealias VoiceTx = io.github.stopthinkingman.kirok.data.db.SuspendTx

/**
 * Everything that writes to `voice_samples`, except the restore. Each entry point is one transaction that asks
 * [enabled] first: a tap or an extraction may outlive the switch, and nothing may be stored once it is off
 * (turning off erases once more after the switch is set, see [VoiceErase.turnOff]).
 */
class VoiceBook(
    private val sql: BackupSql,
    private val tx: VoiceTx,
    private val enabled: suspend () -> Boolean,
    /** Fingerprints on, automatic samples on, no restore running. */
    private val autoEnabled: suspend () -> Boolean,
    private val index: SearchIndexer,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // ---- user actions

    /** A direct recording. Null: fingerprints are off. */
    suspend fun enroll(
        name: String, isSelf: Boolean, modelId: String, vector: FloatArray, channel: String, speechMs: Long,
    ): Long? = tx.run {
        if (!enabled()) return@run null
        require(vector.isNotEmpty()) { "empty voice vector" }
        val id = ensureProfile(name, isSelf)
        addUser(id, modelId, vector, channel, speechMs)
        id
    }

    /**
     * Enrolls the stored vector of a speaker the user named and links the name to the profile. Null: off, or no usable
     * vector. [saved]: the name was saved before its voice was computed, which takes seconds. If the speaker is called
     * something else by now, the user has changed it: neither the name nor the voice of the earlier one is stored.
     * [still]: the request has not been taken back ([PendingVoice]).
     */
    suspend fun register(
        recordingId: Long, speaker: String, aliasRaw: String, isSelf: Boolean = false, decision: String? = null, saved: Boolean = false,
        still: suspend () -> Boolean = { true },
    ): Long? = tx.run {
        if (!enabled() || !still()) return@run null
        if (saved && sql.string("SELECT alias FROM speaker_aliases WHERE recordingId = ? AND speaker = ?", listOf(recordingId, speaker)) != VoiceStore.cleanName(aliasRaw)) return@run null
        val sv = speakerVoice(recordingId, speaker) ?: return@run null
        if (sv.decision == VoiceMatcher.DECISION_UNRELIABLE) return@run null
        val alias = VoiceStore.cleanName(aliasRaw)
        require(alias.isNotBlank()) { "이름이 비어 있습니다" }
        val profileId = ensureProfile(alias, isSelf)
        addUser(profileId, sv.modelId, sv.vector, sv.channel, sv.speechMs)
        link(recordingId, speaker, alias, profileId)
        if (decision != null) decide(recordingId, speaker, decision)
        profileId
    }

    /**
     * "○○일 수 있어요" accepted: the name, and the vector as a confirmed sample of its own channel, so that a voice known
     * from the microphone becomes known on calls too. False: off, or the profile is gone.
     */
    suspend fun accept(recordingId: Long, speaker: String, profileId: Long, modelId: String): Boolean = tx.run {
        if (!enabled()) return@run false
        val name = sql.string("SELECT name FROM voice_profiles WHERE id = ?", listOf(profileId)) ?: return@run false
        val sv = speakerVoice(recordingId, speaker)
        if (sv != null && sv.modelId == modelId && sv.decision != VoiceMatcher.DECISION_UNRELIABLE) {
            addUser(profileId, sv.modelId, sv.vector, sv.channel, sv.speechMs)
        }
        decide(recordingId, speaker, VoiceMatcher.DECISION_AUTO)
        link(recordingId, speaker, name, profileId)
        true
    }

    /**
     * The user saves [name] for a speaker. The same name as the profile an automatic sample went to confirms that
     * sample; [setAlias] would otherwise take it back ([VoiceRecall]), hence before it and in one transaction.
     */
    suspend fun named(recordingId: Long, speaker: String, name: String, setAlias: suspend () -> Unit) = tx.run {
        if (enabled()) {
            val id = sql.long(
                "SELECT s.profileId FROM voice_samples s JOIN voice_profiles p ON p.id = s.profileId " +
                    "WHERE s.origin = 'auto' AND s.sourceRecordingId = ? AND s.sourceSpeaker = ? AND p.name = ? LIMIT 1",
                listOf(recordingId, speaker, name),
            )
            if (id != null) {
                sql.exec("$CONFIRM WHERE origin = 'auto' AND profileId = ? AND sourceRecordingId = ? AND sourceSpeaker = ?", listOf(clock(), id, recordingId, speaker))
                trim(id)
            }
        }
        setAlias()
    }

    suspend fun clearAuto(profileId: Long) = tx.run {
        sql.exec("DELETE FROM voice_samples WHERE profileId = ? AND origin = 'auto'", listOf(profileId))
    }

    // ---- automatic

    /**
     * Adds the voice of a speaker that was just matched to [profileId] on its own, when [VoiceAutoLearn] allows it.
     * Only a name the app gave: a name stored before that was written down counts as the user's, which confirms no voice.
     * Not from an imported file: it may be a call that nothing marks as one.
     * [segments]: how many voice segments were compared with each other (handed over, not stored).
     * [unchanged]: transcript and speaker corrections are still those the vector was computed from.
     */
    suspend fun learnAuto(
        recordingId: Long, speaker: String, profileId: Long, segments: Int, unchanged: suspend () -> Boolean = { true },
    ): Boolean = tx.run {
        if (!enabled() || !autoEnabled() || !unchanged()) return@run false
        val linked = sql.long(
            "SELECT COUNT(*) FROM speaker_aliases a JOIN recordings r ON r.id = a.recordingId " +
                "WHERE a.recordingId = ? AND a.speaker = ? AND a.origin = 'voice' AND a.byApp = 1 AND a.profileId = ? AND r.deletedAtMs IS NULL AND r.source NOT IN ('CALL', 'IMPORTED')",
            listOf(recordingId, speaker, profileId),
        )
        val sv = speakerVoice(recordingId, speaker)
        if (linked != 1L || sv == null || sv.decision != VoiceMatcher.DECISION_AUTO || sv.matchedProfileId != profileId) return@run false
        if (!VoiceAutoLearn.eligible(sv.vector, sv.modelId, sv.channel, sv.speechMs, sv.consistency, segments, profileId, confirmed())) return@run false
        val mine = samples(profileId)
        if (mine.any { it.auto && it.sourceRecordingId == recordingId }) return@run false
        if (mine.count { !it.auto } >= VoiceStore.MAX_SAMPLES_PER_PROFILE) return@run false
        if (mine.any { it.modelId == sv.modelId && VoiceLearnRules.sameSample(it.vector, sv.vector) }) return@run false
        insert(profileId, sv.modelId, sv.vector, sv.channel, sv.speechMs, recordingId to speaker)
        trim(profileId)
        true
    }

    // ---- rules shared by every path (inside the caller's transaction)

    private fun addUser(profileId: Long, modelId: String, raw: FloatArray, channel: String, speechMs: Long) {
        val vector = VoiceMath.l2Normalize(raw)
        // Re-saving the same speaker (renaming twice, the chip after a rename) must not stack identical samples.
        val same = samples(profileId).filter { it.modelId == modelId && VoiceLearnRules.sameSample(it.vector, vector) }
        when {
            same.any { !it.auto } -> Unit
            same.isNotEmpty() -> sql.exec("$CONFIRM WHERE id = ?", listOf(clock(), same.first().id))
            else -> insert(profileId, modelId, vector, channel, speechMs, null)
        }
        trim(profileId)
        sql.exec("UPDATE voice_profiles SET updatedAtMs = ? WHERE id = ?", listOf(clock(), profileId))
    }

    fun trim(profileId: Long) = trim(sql, profileId)

    /**
     * After the user took back a confirmed sample: automatic samples of a channel with no confirmed one left were
     * accepted because of it, so they go too.
     */
    fun dropUnfounded(profileId: Long) = sql.exec(
        "DELETE FROM voice_samples WHERE profileId = ? AND origin = 'auto' AND NOT EXISTS (SELECT 1 FROM voice_samples u " +
            "WHERE u.profileId = voice_samples.profileId AND u.modelId = voice_samples.modelId AND u.channel = voice_samples.channel AND u.origin = 'user')",
        listOf(profileId),
    )

    private fun ensureProfile(rawName: String, isSelf: Boolean): Long {
        val name = VoiceStore.cleanName(rawName)
        require(name.isNotBlank()) { "프로필 이름이 비어 있습니다" }
        val now = clock()
        val existing = sql.long("SELECT id FROM voice_profiles WHERE name = ? LIMIT 1", listOf(name))
        if (existing != null) {
            if (isSelf) sql.exec("UPDATE voice_profiles SET isSelf = 1, updatedAtMs = ? WHERE id = ? AND isSelf = 0", listOf(now, existing))
            return existing
        }
        return sql.insert("voice_profiles", mapOf("name" to name, "isSelf" to if (isSelf) 1L else 0L, "createdAtMs" to now, "updatedAtMs" to now, "uid" to VoiceProfileEntity.newUid()))
    }

    private fun insert(profileId: Long, modelId: String, vector: FloatArray, channel: String, speechMs: Long, source: Pair<Long, String>?) {
        val normalized = VoiceMath.l2Normalize(vector)
        sql.insert(
            "voice_samples",
            mapOf(
                "profileId" to profileId, "modelId" to modelId, "dim" to normalized.size.toLong(),
                "vector" to VoiceStore.encodeVector(normalized), "channel" to channel, "speechMs" to speechMs, "createdAtMs" to clock(),
                "origin" to if (source == null) VoiceSampleEntity.ORIGIN_USER else VoiceSampleEntity.ORIGIN_AUTO,
                "sourceRecordingId" to source?.first, "sourceSpeaker" to source?.second,
            ),
        )
    }

    /** Only for what the user does: the name is the user's from now on. */
    private suspend fun link(recordingId: Long, speaker: String, alias: String, profileId: Long) {
        sql.exec(
            "INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId, byApp) VALUES (?, ?, ?, 'voice', ?, 0) " +
                "ON CONFLICT(recordingId, speaker) DO UPDATE SET alias = excluded.alias, origin = excluded.origin, profileId = excluded.profileId, byApp = 0",
            listOf(recordingId, speaker, alias, profileId),
        )
        sql.exec("UPDATE recordings SET transcriptRev = transcriptRev + 1, updatedAtMs = ? WHERE id = ?", listOf(clock(), recordingId))
        index.refresh(recordingId)
    }

    private fun decide(recordingId: Long, speaker: String, decision: String) =
        sql.exec("UPDATE speaker_voice SET decision = ? WHERE recordingId = ? AND speaker = ?", listOf(decision, recordingId, speaker))

    private fun confirmed(): List<VoiceMatcher.Profile> =
        sql.query("SELECT * FROM voice_samples WHERE origin = 'user'").map(::row).groupBy { it.profileId }
            .map { (id, rows) -> VoiceMatcher.Profile(id, "", samples = rows.map { VoiceMatcher.Sample(it.modelId, it.channel, it.vector) }) }

    private fun samples(profileId: Long): List<Row> = sql.query("SELECT * FROM voice_samples WHERE profileId = ?", listOf(profileId)).map(::row)

    private class Row(
        val id: Long, val profileId: Long, val modelId: String, val channel: String, val vector: FloatArray,
        val createdAtMs: Long, val auto: Boolean, val sourceRecordingId: Long?,
    )

    private fun row(r: SqlRow): Row {
        val bytes = r["vector"] as? ByteArray ?: ByteArray(0)
        return Row(
            id = r.num("id")!!, profileId = r.num("profileId")!!, modelId = r["modelId"].toString(), channel = r["channel"].toString(),
            vector = VoiceStore.decodeVector(bytes, bytes.size / 4), createdAtMs = r.num("createdAtMs") ?: 0L,
            auto = r["origin"] == VoiceSampleEntity.ORIGIN_AUTO, sourceRecordingId = r.num("sourceRecordingId"),
        )
    }

    private class Voice(
        val modelId: String, val vector: FloatArray, val channel: String, val speechMs: Long, val consistency: Double,
        val decision: String, val matchedProfileId: Long?,
    )

    private fun speakerVoice(recordingId: Long, speaker: String): Voice? =
        sql.query("SELECT * FROM speaker_voice WHERE recordingId = ? AND speaker = ?", listOf(recordingId, speaker)).firstOrNull()?.let { r ->
            val bytes = r["vector"] as? ByteArray ?: return null
            Voice(
                modelId = r["modelId"].toString(), vector = VoiceStore.decodeVector(bytes, bytes.size / 4), channel = r["channel"].toString(),
                speechMs = r.num("speechMs") ?: 0L, consistency = (r["consistency"] as? Number)?.toDouble() ?: 0.0,
                decision = r["decision"].toString(), matchedProfileId = r.num("matchedProfileId"),
            )
        }

    private fun SqlRow.num(key: String): Long? = (this[key] as? Number)?.toLong()

    companion object {
        /**
         * At most [VoiceStore.MAX_SAMPLES_PER_PROFILE] samples, [VoiceAutoLearn.MAX_PER_PROFILE] of them automatic and
         * one automatic per recording. Automatic ones go first, oldest first; a user sample only makes room for a user
         * sample. Used by every path that adds or moves samples, the restore included.
         */
        fun trim(sql: BackupSql, profileId: Long) {
            val rows = sql.query("SELECT id, origin, sourceRecordingId FROM voice_samples WHERE profileId = ? ORDER BY createdAtMs DESC, id DESC", listOf(profileId))
            val (auto, user) = rows.partition { it["origin"] == VoiceSampleEntity.ORIGIN_AUTO }
            val keepUser = user.take(VoiceStore.MAX_SAMPLES_PER_PROFILE)
            val keepAuto = auto.distinctBy { it["sourceRecordingId"] }
                .take(minOf(VoiceAutoLearn.MAX_PER_PROFILE, VoiceStore.MAX_SAMPLES_PER_PROFILE - keepUser.size))
            val keep = (keepUser + keepAuto).map { it["id"] }.toSet()
            rows.filter { it["id"] !in keep }.forEach { sql.exec("DELETE FROM voice_samples WHERE id = ?", listOf(it["id"])) }
        }

        /** The user confirmed the automatic sample [id] (in a backup). */
        fun confirm(sql: BackupSql, id: Long, nowMs: Long) = sql.exec("$CONFIRM WHERE id = ?", listOf(nowMs, id))

        /** An automatic sample becomes a confirmed one: it no longer belongs to its recording. */
        private const val CONFIRM = "UPDATE voice_samples SET origin = 'user', sourceRecordingId = NULL, sourceSpeaker = NULL, createdAtMs = ?"
    }
}

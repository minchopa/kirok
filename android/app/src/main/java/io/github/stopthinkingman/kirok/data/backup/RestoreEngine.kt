package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.data.backup.BackupRows.long
import io.github.stopthinkingman.kirok.data.backup.BackupRows.str
import io.github.stopthinkingman.kirok.data.backup.BackupRows.with
import io.github.stopthinkingman.kirok.data.backup.BackupRows.without
import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.TermSuggestionEntity
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import io.github.stopthinkingman.kirok.data.db.TombstoneTables
import io.github.stopthinkingman.kirok.data.db.VoiceProfileEntity
import io.github.stopthinkingman.kirok.data.db.VoiceSampleEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.moments.JpegSanitizer
import io.github.stopthinkingman.kirok.voice.VoiceBook
import io.github.stopthinkingman.kirok.voice.VoiceStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Verified objects of one snapshot (staging directory or test map). */
fun interface ObjectSource {
    fun open(sha: String): InputStream?
}

/** One restored photo: staged object → `filesDir/attachments/<dest>` after re-sanitizing (§6.4 ④). */
@Serializable
data class PhotoMove(val sha: String, val dest: String, val momentId: Long)

/**
 * Applies a snapshot (BACKUP_PLAN §6.3/§6.4): globals → units → ledger → ask threads → FTS rebuild → commit mark, all in
 * ONE transaction (all or nothing). Photos are moved after the commit following a plan written in the same
 * transaction, so a process death right after the commit can finish them ([recover]).
 */
class RestoreEngine(
    private val sql: BackupSql,
    private val objects: ObjectSource,
    private val attachmentsDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uuid: () -> String = { UUID.randomUUID().toString() },
) {
    data class Options(val reviveDeleted: Boolean = false, val importSettings: Boolean = false)

    data class Preview(
        val manifest: SnapshotManifest,
        val toImport: Int,
        val existing: Int,
        val tombstones: Int,
        /** Live in the backup, deleted on this device (only restored with "삭제한 녹음도 되살리기"). */
        val locallyDeleted: Int,
        val audio: Int,
        val emptyDevice: Boolean,
        /** `stt_engine` stored in the backup's settings (shown before "설정도 가져오기"). */
        val sttEngine: String?,
    )

    data class Result(
        val snapshotId: String,
        val inserted: Int,
        val filled: Int,
        val existing: Int,
        val tombstones: Int,
        val skippedDeleted: Int,
        val skippedInFlight: Int,
        val failedThreads: Int,
        /** SAF folders in the backup: tree grants do not travel, the user registers them again (§3.3). */
        val safFolders: List<String>,
        /** Settings to apply after the commit (empty device + "설정도 가져오기" only), else null. */
        val settings: Map<String, JsonPrimitive>?,
        val photos: List<PhotoMove>,
        val remap: IdRemap,
        /** Voice profiles left out by [restoreVoice]: their name is taken here and no confirmed voice tells whose it is. */
        val skippedVoices: Int = 0,
    ) {
        /** For the result screen; null when there is nothing to tell. */
        val voiceNote: String? get() = if (skippedVoices == 0) null
            else "같은 이름의 프로필이 있고 확인된 목소리가 없어 음성 지문은 복원하지 않았습니다. 화자 이름은 그대로입니다 (프로필 ${skippedVoices}개)"
    }

    // ---- reading objects

    fun readText(sha: String, cap: Long = BackupFormat.MAX_UNIT_BYTES): String {
        val bytes = readVerified(sha, cap)
        return BackupFormat.gunzip(bytes.inputStream(), cap)
    }

    private fun readVerified(sha: String, cap: Long): ByteArray {
        if (!BackupFormat.isHash(sha)) throw BackupException.Corrupt("bad_hash")
        val input = objects.open(sha) ?: throw BackupException.Corrupt("missing_object")
        val out = ByteArrayOutputStream()
        input.use { BackupFormat.copyCapped(it, out, cap) }
        val bytes = out.toByteArray()
        if (BackupFormat.sha256(bytes) != sha) throw BackupException.Corrupt("hash_mismatch")
        return bytes
    }

    fun unit(ref: UnitRef): UnitObject = BackupFormat.json.decodeFromString(UnitObject.serializer(), readText(ref.objectSha))

    // ---- local lookups

    private val columns = HashMap<String, Set<String>>()
    private fun columnsOf(table: String): Set<String> = columns.getOrPut(table) {
        sql.query("PRAGMA table_info(`$table`)").mapNotNull { it["name"] as? String }.toSet()
    }

    private var legacyIndex: Map<String, RecordingEntity>? = null

    private fun localByKey(key: String): RecordingEntity? {
        if (key.startsWith("legacy-")) {
            val idx = legacyIndex ?: sql.query("SELECT id FROM recordings WHERE audioSha256 IS NULL").mapNotNull { localRow(it) }
                .associateBy { BackupExporter.keyOf(it) }.also { legacyIndex = it }
            return idx[key]
        }
        return sql.query("SELECT id FROM recordings WHERE audioSha256 = ? LIMIT 1", listOf(key)).firstOrNull()?.let(::localRow)
    }

    /** The whole row, of any size. */
    private fun localRow(found: SqlRow): RecordingEntity? =
        BackupExporter.readRow(sql, (found.getValue("id") as Number).toLong())?.let { BackupRows.recording(BackupRows.toJson(it)) }

    private fun isEmptyDevice() = (sql.long("SELECT COUNT(*) FROM recordings") ?: 0L) == 0L

    fun preview(m: SnapshotManifest): Preview {
        BackupFormat.checkReadable(m)
        var import = 0; var existing = 0; var tomb = 0; var deleted = 0
        for (u in m.units.distinctBy { it.key }) {
            val local = localByKey(u.key)
            when {
                u.tombstone -> tomb++
                local == null -> import++
                local.deletedAtMs != null -> deleted++
                else -> existing++
            }
        }
        val engine = m.globals.settings?.let { sha ->
            runCatching { BackupFormat.json.decodeFromString(SettingsObject.serializer(), readText(sha)).values["stt_engine"] }
                .getOrNull()?.let { (it as? JsonPrimitive)?.content }
        }
        legacyIndex = null
        return Preview(m, import, existing, tomb, deleted, m.audioHashes().size, isEmptyDevice(), engine)
    }

    // ---- apply

    fun apply(m: SnapshotManifest, options: Options): Result {
        BackupFormat.checkReadable(m)
        if (!BackupFormat.SNAPSHOT_ID.matches(m.snapshotId)) throw BackupException.Corrupt("bad_snapshot_id")
        val now = clock()
        return sql.tx {
            legacyIndex = null
            val empty = isEmptyDevice()
            val remap = IdRemap()
            currentRemap = remap
            val photos = mutableListOf<PhotoMove>()
            val saf = mutableListOf<String>()
            var inserted = 0; var filled = 0; var existing = 0; var tombstones = 0; var skippedDeleted = 0; var inFlight = 0

            // 1. globals that recordings point to
            m.globals.templates?.let { restoreTemplates(rows(it), remap) }
            m.globals.collections?.let { restoreCollections(rows(it), remap) }
            m.globals.glossary?.let { restoreGlossary(rows(it)) }
            m.globals.sources?.let { restoreSources(rows(it), remap, now, saf) }
            val voice = m.globals.voice?.let { sha -> runCatching { BackupFormat.json.decodeFromString(VoiceObject.serializer(), readText(sha)) }.getOrNull() }
            val skippedVoices = voice?.let { restoreVoice(it, remap) } ?: 0
            m.globals.termSuggestions?.let { restoreTermSuggestions(rows(it)) }

            // 2. recordings, one unit at a time (a unit is processed as a whole, §6.3)
            val seen = HashSet<String>()
            for (ref in m.units) {
                if (!seen.add(ref.key)) continue
                val unit = unit(ref)
                if (unit.key != ref.key) throw BackupException.Corrupt("unit_key")
                val placeholder = RestoredAudio.placeholder(unit.key)
                val backup = BackupRows.recording(unit.recording.with("mediaUri" to placeholder))
                if (BackupExporter.keyOf(backup) != unit.key) throw BackupException.Corrupt("unit_key")
                val tomb = backup.deletedAtMs != null
                val oldId = backup.id
                val local = localByKey(unit.key)
                val normalized = RestoreNormalizer.recording(backup, placeholder).copy(
                    collectionId = remap.collection(backup.collectionId),
                    sourceId = remap.source(backup.sourceId),
                )
                when (RestoreMerger.decide(backup, tomb, local, options.reviveDeleted)) {
                    RestoreMerger.Action.INSERT, RestoreMerger.Action.INSERT_TOMBSTONE -> {
                        val keepId = oldId > 0 && sql.long("SELECT COUNT(*) FROM recordings WHERE id = ?", listOf(oldId)) == 0L
                        val row = recordingRow(if (keepId) normalized else normalized.copy(id = 0), keepId)
                        val id = sql.insert("recordings", row)
                        if (id <= 0) {
                            // DbGuards refused a second row with the same audio: never attach children blindly (U-7).
                            val holder = localByKey(unit.key)
                            if (holder != null) { remap.recordings[oldId] = holder.id; existing++ }
                            continue
                        }
                        remap.recordings[oldId] = id
                        if (tomb) { tombstones++; continue }
                        insertChildren(id, unit, photos)
                        inserted++
                    }
                    RestoreMerger.Action.FILL, RestoreMerger.Action.REVIVE -> {
                        val revive = local!!.deletedAtMs != null
                        if (revive && !RecordingDeleter.isPurged(local) && local.transcriptText != null) {
                            // Deleted, but its contents are still here (30 days after a deletion on the web).
                            sql.exec("UPDATE recordings SET deletedAtMs = NULL, updatedAtMs = ? WHERE id = ?", listOf(now, local.id))
                            remap.recordings[oldId] = local.id
                            filled++
                            continue
                        }
                        val next = RestoreMerger.fill(local, normalized, revive)
                        updateRecording(next)
                        (TombstoneTables.PURGED - RestoreMerger.KEEP_ROWS.keys).forEach { t -> sql.exec("DELETE FROM `$t` WHERE recordingId = ?", listOf(local.id)) }
                        // An open budget reservation of the local row is given back (§6.3).
                        sql.exec("DELETE FROM cost_ledger WHERE recordingId = ? AND interactionId IS NULL", listOf(local.id))
                        remap.recordings[oldId] = local.id
                        insertChildren(local.id, unit, photos)
                        filled++
                    }
                    RestoreMerger.Action.SKIP_EXISTS -> { remap.recordings[oldId] = local!!.id; if (tomb) tombstones++ else existing++ }
                    RestoreMerger.Action.SKIP_DELETED -> { remap.recordings[oldId] = local!!.id; if (tomb) tombstones++ else skippedDeleted++ }
                    RestoreMerger.Action.SKIP_IN_FLIGHT -> { remap.recordings[oldId] = local!!.id; inFlight++ }
                }
            }

            voice?.let { restoreAutoSamples(it, remap) }

            // 3. billing history and multi-recording questions (they reference recordings)
            m.globals.ledger?.let { restoreLedger(rows(it), remap) }
            var failedThreads = 0
            for (sha in m.globals.askThreads) if (!restoreThread(sha, remap)) failedThreads++

            val settings = if (empty && options.importSettings) m.globals.settings?.let { sha ->
                BackupFormat.json.decodeFromString(SettingsObject.serializer(), readText(sha)).values
                    .filterKeys { it in BackupSettingsPolicy.RESTORABLE }
                    .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.let { k to it } }.toMap()
            } else null

            // 4. search index + commit mark + photo plan, inside the same transaction
            sql.exec("INSERT INTO recordings_fts(recordings_fts) VALUES('rebuild')")
            setMeta(KEY_COMMITTED, m.snapshotId)
            setMeta(KEY_PLAN, BackupFormat.json.encodeToString(ListSerializer(PhotoMove.serializer()), photos))
            Result(m.snapshotId, inserted, filled, existing, tombstones, skippedDeleted, inFlight, failedThreads, saf, settings, photos, remap, skippedVoices)
        }
    }

    private fun rows(sha: String): List<JsonObject> = BackupFormat.json.decodeFromString(RowsObject.serializer(), readText(sha)).rows

    private fun recordingRow(r: RecordingEntity, keepId: Boolean): SqlRow {
        val o = BackupRows.recordingJson(r)
        return BackupRows.toSql(if (keepId) o else o.without(listOf("id")), columnsOf("recordings"))
    }

    private fun updateRecording(r: RecordingEntity) {
        val values = BackupRows.toSql(BackupRows.recordingJson(r).without(listOf("id")), columnsOf("recordings"))
        val sets = values.keys.joinToString(", ") { "`$it` = ?" }
        sql.exec("UPDATE recordings SET $sets WHERE id = ?", values.values.toList() + r.id)
    }

    /** Inserts a row with only this device's real columns (JSON keys are never trusted as SQL). Keeps `id` when free. */
    private fun insertRow(table: String, o: JsonObject, keepId: Boolean = true): Long {
        // Excluded (run-time) columns are overwritten by RestoreNormalizer before this point, never taken from the backup.
        var values = BackupRows.toSql(o, columnsOf(table))
        val id = (values["id"] as? Number)?.toLong()
        if ("id" in values && (!keepId || id == null || id <= 0 || (sql.long("SELECT COUNT(*) FROM `$table` WHERE id = ?", listOf(id)) ?: 0L) > 0L)) {
            values = values - "id"
        }
        return sql.insert(table, values)
    }

    private fun insertChildren(recordingId: Long, unit: UnitObject, photos: MutableList<PhotoMove>) {
        val nowPhotos = sql.long("SELECT COUNT(*) FROM moments WHERE recordingId = ? AND photoPath IS NOT NULL", listOf(recordingId)) ?: 0L
        var photoCount = nowPhotos.toInt()
        for (table in BackupTables.UNIT_CHILDREN) {
            val rows = unit.children[table].orEmpty()
            val cap = if (table == "summaries") SummaryEntity.MAX_PER_RECORDING else BackupFormat.MAX_CHILD_ROWS
            val seenKeys = HashSet<String>()
            val same = RestoreMerger.KEEP_ROWS[table]
            val here = if (same == null) emptySet() else
                sql.query("SELECT ${same.joinToString { "`$it`" }} FROM `$table` WHERE recordingId = ?", listOf(recordingId)).map { r -> same.map { r[it]?.toString() } }.toSet()
            var n = 0
            for (raw in rows) {
                if (n >= cap) break
                // A child always belongs to the unit's recording, whatever the backup says (R-6).
                var o = raw.with("recordingId" to recordingId)
                val uniq = when (table) {
                    "speaker_aliases" -> o.str("speaker")
                    "transcript_edits", "polished_utterances" -> o.long("wordStart")?.toString()
                    "summaries" -> o.str("templateKey")
                    else -> null
                }
                if (uniq != null && !seenKeys.add(uniq)) continue
                if (same != null && same.map { (o[it] as? JsonPrimitive)?.contentOrNull } in here) continue
                if (table == "summaries") {
                    o = RestoreNormalizer.summary(o)
                    o.str("templateKey")?.let { o = o.with("templateKey" to remapKey(it)) }
                }
                if (table == "transcript_edits") {
                    // M2: missing (older backup) or unknown origin → a user edit.
                    o = o.with("origin" to TranscriptEditor.normalizeOrigin(o.str("origin")))
                }
                if (table == "speaker_aliases") {
                    val pid = o.long("profileId")
                    o = o.with("profileId" to pid?.let { currentRemap?.voiceProfile(it) })
                }
                var photo: String? = null
                if (table == "moments") {
                    o = o.with("sessionId" to null, "photoPath" to null)
                    photo = o.str("photo")?.takeIf { BackupFormat.isHash(it) && photoCount < MomentEntity.MAX_PHOTOS }
                    o = o.without(listOf("photo"))
                    if (photo != null) {
                        o = o.with("photoPath" to IdRemap.photoPath(recordingId, uuid()))
                        photoCount++
                    }
                }
                val id = insertRow(table, o)
                if (id > 0) n++
                if (photo != null && id > 0) photos += PhotoMove(photo, o.str("photoPath")!!, id)
            }
        }
    }

    private var currentRemap: IdRemap? = null
    private fun remapKey(k: String) = currentRemap?.summaryTemplateKey(k) ?: k

    private fun restoreTemplates(rows: List<JsonObject>, remap: IdRemap) {
        val local = sql.query("SELECT id, name, instructions, sectionsJson FROM summary_templates")
        for (o in rows) {
            val old = o.long("id") ?: continue
            val match = local.firstOrNull {
                it["name"] == o.str("name") && it["instructions"] == o.str("instructions") && it["sectionsJson"] == o.str("sectionsJson")
            }
            remap.templates[old] = match?.let { (it["id"] as Number).toLong() } ?: insertRow("summary_templates", o).takeIf { it > 0 } ?: continue
        }
    }

    private fun restoreCollections(rows: List<JsonObject>, remap: IdRemap) {
        val local = sql.query("SELECT id, name FROM collections")
        for (o in rows) {
            val old = o.long("id") ?: continue
            val match = local.firstOrNull { it["name"] == o.str("name") }
            remap.collections[old] = match?.let { (it["id"] as Number).toLong() } ?: insertRow("collections", o).takeIf { it > 0 } ?: continue
        }
    }

    /** `term` is unique: the local entry always wins. */
    private fun restoreGlossary(rows: List<JsonObject>) {
        for (o in rows) {
            val term = o.str("term")?.takeIf { it.isNotBlank() } ?: continue
            if ((sql.long("SELECT COUNT(*) FROM glossary_terms WHERE term = ?", listOf(term)) ?: 0L) > 0L) continue
            insertRow("glossary_terms", o)
        }
    }

    private fun restoreSources(rows: List<JsonObject>, remap: IdRemap, now: Long, saf: MutableList<String>) {
        val local = sql.query("SELECT * FROM watch_sources").map { BackupRows.source(BackupRows.toJson(it)) }
        for (o in rows) {
            val s = runCatching { BackupRows.source(o.with("cutoffMs" to (o.long("cutoffMs") ?: now))) }.getOrNull() ?: continue
            if (s.kind == WatchSourceEntity.KIND_SAF) { if (s.removedAtMs == null) saf += s.displayName; continue }
            val same = local.firstOrNull { it.kind == s.kind && it.volume == s.volume && it.relativePath == s.relativePath }
            if (same != null) { remap.sources[s.id] = same.id; continue } // an existing local folder is never touched
            val clean = RestoreNormalizer.source(s, now) ?: continue
            val fixed = clean.copy(
                defaultTemplateKey = remap.templateKey(clean.defaultTemplateKey),
                extraTemplateKeys = remap.autoRule(clean.extraTemplateKeys),
                defaultCollectionId = remap.collection(clean.defaultCollectionId),
            )
            val id = insertRow("watch_sources", BackupRows.sourceJson(fixed))
            if (id > 0) remap.sources[s.id] = id
        }
    }

    /** `(term, misheard)` is unique: the local row always wins. */
    private fun restoreTermSuggestions(rows: List<JsonObject>) {
        for (o in rows) {
            val term = o.str("term")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val misheard = o.str("misheard")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if ((sql.long("SELECT COUNT(*) FROM term_suggestions WHERE term = ? AND misheard = ?", listOf(term, misheard)) ?: 0L) > 0L) continue
            val status = o.str("status")?.takeIf { it in TERM_STATUSES } ?: TermSuggestionEntity.STATUS_PENDING
            val source = o.str("source")?.takeIf { it in TERM_SOURCES } ?: TermSuggestionEntity.SOURCE_EDIT
            val count = (o.long("count") ?: 1L).coerceAtLeast(1L)
            insertRow("term_suggestions", o.with("term" to term, "misheard" to misheard, "status" to status, "source" to source, "count" to count))
        }
    }

    /**
     * Voice profiles joined with those of the same person ([VoiceMerge]), others next to them under a name of their own;
     * samples deduplicated per (profile, model, vector hash). Older backups: no uid, and all samples confirmed.
     * Returns how many profiles were left out.
     */
    private fun restoreVoice(obj: VoiceObject, remap: IdRemap): Int {
        var skipped = 0
        val voices = obj.samples.filterNot(::isAuto).groupBy({ it.long("profileId") }) { o ->
            vectorOf(o)?.let { VoiceMerge.Voice(o.str("modelId").orEmpty(), o.str("channel") ?: "mic", VoiceStore.decodeVector(it, it.size / 4)) }
        }
        val local = localProfiles().toMutableList()
        val taken = local.mapTo(HashSet()) { it.name }
        for (o in obj.profiles) {
            val old = o.long("id") ?: continue
            val name = o.str("name")?.trim()?.takeIf { it.isNotBlank() } ?: continue
            val backup = VoiceMerge.Profile(old, o.str("uid").orEmpty(), name, voices[old].orEmpty().filterNotNull())
            val same = VoiceMerge.match(backup, local)
            if (same != null) {
                remap.voiceProfiles[old] = same.id
                continue
            }
            // Nothing to keep of it, and nothing to tell whether it is the one with that name.
            if (name in taken && backup.voices.isEmpty()) { skipped++; continue }
            val free = VoiceMerge.freeName(name, taken)
            val uid = backup.uid.ifBlank { VoiceProfileEntity.newUid() }
            var row = o.with("name" to free, "uid" to uid)
            // This phone has one owner: "나" of another backup is a person like any other.
            if (sql.long("SELECT 1 FROM voice_profiles WHERE isSelf = 1 LIMIT 1") != null) row = row.with("isSelf" to false)
            val id = insertRow("voice_profiles", row)
            if (id <= 0) continue
            remap.voiceProfiles[old] = id
            taken += free
            local += VoiceMerge.Profile(id, uid, free, backup.voices)
        }
        insertSamples(obj.samples.filterNot(::isAuto), remap) { _, _ -> SAMPLE_BY_USER }
        return skipped
    }

    /**
     * Automatic samples, once the recordings are in: only next to the speaker they came from, found through the new id
     * and still carrying the automatic name of that profile. Anything else could not be taken back later, or would
     * belong to another recording, so it is left out; the profile keeps its confirmed samples.
     */
    private fun restoreAutoSamples(obj: VoiceObject, remap: IdRemap) = insertSamples(obj.autoSamples + obj.samples.filter(::isAuto), remap) { o, profileId ->
        val recordingId = o.long("sourceRecordingId")?.let { remap.recordings[it] }
        val speaker = o.str("sourceSpeaker")
        val linked = recordingId != null && speaker != null && sql.long(
            "SELECT COUNT(*) FROM speaker_aliases a JOIN recordings r ON r.id = a.recordingId " +
                "WHERE a.recordingId = ? AND a.speaker = ? AND a.origin = 'voice' AND a.profileId = ? AND r.deletedAtMs IS NULL",
            listOf(recordingId, speaker, profileId),
        ) == 1L
        if (linked) mapOf("origin" to VoiceSampleEntity.ORIGIN_AUTO, "sourceRecordingId" to recordingId, "sourceSpeaker" to speaker) else null
    }

    private fun isAuto(o: JsonObject) = o.str("origin") == VoiceSampleEntity.ORIGIN_AUTO

    private fun localProfiles(): List<VoiceMerge.Profile> {
        val voices = sql.query("SELECT profileId, modelId, channel, vector FROM voice_samples WHERE origin = 'user'").groupBy({ (it["profileId"] as Number).toLong() }) { r ->
            (r["vector"] as? ByteArray)?.takeIf { it.isNotEmpty() && it.size % 4 == 0 }
                ?.let { VoiceMerge.Voice(r["modelId"].toString(), r["channel"].toString(), VoiceStore.decodeVector(it, it.size / 4)) }
        }
        return sql.query("SELECT id, uid, name FROM voice_profiles ORDER BY id").map { r ->
            val id = (r["id"] as Number).toLong()
            VoiceMerge.Profile(id, r["uid"] as? String ?: "", r["name"].toString(), voices[id].orEmpty().filterNotNull())
        }
    }

    /** The stored vector of a sample in a backup, null when it is damaged. */
    private fun vectorOf(o: JsonObject): ByteArray? {
        val bytes = o.str("vector")?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() } ?: return null
        val dim = (o.long("dim") ?: (bytes.size / 4).toLong()).toInt()
        return bytes.takeIf { dim > 0 && it.size == dim * 4 }
    }

    /** [source]: the origin columns for a sample of this (new) profile, or null to leave the sample out. */
    private fun insertSamples(rows: List<JsonObject>, remap: IdRemap, source: (JsonObject, Long) -> SqlRow?) {
        val known = HashMap<String, SqlRow>()
        for (row in sql.query("SELECT id, profileId, modelId, vector, origin FROM voice_samples")) {
            val pid = (row["profileId"] as Number).toLong()
            val model = row["modelId"] as? String ?: ""
            val bytes = row["vector"] as? ByteArray ?: ByteArray(0)
            known["$pid|$model|${BackupFormat.sha256(bytes)}"] = row
        }
        for (o in rows) {
            val oldProfile = o.long("profileId") ?: continue
            val profileId = remap.voiceProfile(oldProfile) ?: continue
            val bytes = vectorOf(o) ?: continue
            val modelId = o.str("modelId")?.takeIf { it.isNotBlank() } ?: continue
            val origin = source(o, profileId) ?: continue
            val key = "$profileId|$modelId|${BackupFormat.sha256(bytes)}"
            val here = known[key]
            if (here != null) {
                // Here only because the app was sure; the backup knows that the user confirmed it.
                if (here["origin"] == VoiceSampleEntity.ORIGIN_AUTO && origin["origin"] == VoiceSampleEntity.ORIGIN_USER) {
                    VoiceBook.confirm(sql, (here["id"] as Number).toLong(), clock())
                    known[key] = here + SAMPLE_BY_USER
                }
                continue
            }
            known[key] = origin
            val values = BackupRows.toSql(o.without(listOf("id")), columnsOf("voice_samples")).toMutableMap()
            values["profileId"] = profileId
            values["modelId"] = modelId
            values["dim"] = (bytes.size / 4).toLong()
            values["vector"] = bytes
            values["channel"] = o.str("channel")?.takeIf { it == "mic" || it == "call" } ?: "mic"
            values["speechMs"] = o.long("speechMs") ?: 0L
            values["createdAtMs"] = o.long("createdAtMs") ?: clock()
            values += origin
            sql.insert("voice_samples", values)
        }
        for (pid in remap.voiceProfiles.values.distinct()) VoiceBook.trim(sql, pid)
    }

    /** Confirmed rows only, and only when this device has not counted that interaction yet (no double total). */
    private fun restoreLedger(rows: List<JsonObject>, remap: IdRemap) {
        for (o in rows) {
            val interaction = o.str("interactionId")?.takeIf { it.isNotBlank() } ?: continue
            if ((sql.long("SELECT COUNT(*) FROM cost_ledger WHERE interactionId = ?", listOf(interaction)) ?: 0L) > 0L) continue
            val rid = o.long("recordingId")
            insertRow("cost_ledger", o.with("recordingId" to (remap.recording(rid) ?: rid)))
        }
    }

    /** One cross-recording question thread; false when it could not be read (skipped, counted). */
    private fun restoreThread(sha: String, remap: IdRemap): Boolean {
        val t = runCatching { BackupFormat.json.decodeFromString(AskThreadObject.serializer(), readText(sha)) }.getOrNull() ?: return false
        val scope = t.thread.str("scopeJson")?.let(remap::scope) ?: return false
        val messages = t.messages.sortedBy { it.long("id") ?: 0L }
        val byMessage = t.sources.groupBy { it.long("messageId") }
        // An answer that drew on a recording without a local counterpart goes, with its question (same rule as delete).
        val drop = HashSet<Long>()
        for ((i, msg) in messages.withIndex()) {
            val id = msg.long("id") ?: continue
            val broken = byMessage[id].orEmpty().any { s -> remap.recording(s.long("recordingId")) == null }
            if (!broken) continue
            drop += id
            messages.subList(0, i).lastOrNull { it.str("role") == "user" }?.long("id")?.let { drop += it }
        }
        val kept = messages.filter { (it.long("id") ?: -1L) !in drop }
        if (kept.isEmpty() || threadIsHere(t.thread, kept)) return true
        val threadId = insertRow("ask_threads", t.thread.with("scopeJson" to scope))
        if (threadId <= 0) return false
        val msgIds = HashMap<Long, Long>()
        for (msg in kept) {
            val old = msg.long("id") ?: continue
            val citations = msg.str("citationsJson")?.let(remap::citations)
            val id = insertRow("ask_thread_messages", msg.with("threadId" to threadId, "citationsJson" to citations))
            if (id > 0) msgIds[old] = id
        }
        for (s in t.sources) {
            val mid = msgIds[s.long("messageId") ?: continue] ?: continue
            val rid = remap.recording(s.long("recordingId")) ?: continue
            if ((sql.long("SELECT COUNT(*) FROM ask_thread_sources WHERE messageId = ? AND recordingId = ?", listOf(mid, rid)) ?: 0L) > 0L) continue
            insertRow("ask_thread_sources", s.with("messageId" to mid, "recordingId" to rid), keepId = false)
        }
        return true
    }

    /** Restored before, and maybe gone on since: every message of the backup is in one thread here. */
    private fun threadIsHere(thread: JsonObject, kept: List<JsonObject>): Boolean {
        fun key(role: Any?, text: Any?, at: Any?) = Triple(role?.toString(), text?.toString(), at?.toString())
        val wanted = kept.map { key(it.str("role"), it.str("text"), it.long("createdAtMs")) }
        return sql.query("SELECT id FROM ask_threads WHERE createdAtMs = ?", listOf(thread.long("createdAtMs"))).any { t ->
            sql.query("SELECT role, text, createdAtMs FROM ask_thread_messages WHERE threadId = ?", listOf(t["id"]))
                .map { key(it["role"], it["text"], it["createdAtMs"]) }.toSet().containsAll(wanted)
        }
    }

    // ---- commit mark, photo moves and interruption recovery (§6.4)

    private fun setMeta(key: String, value: String?) {
        sql.exec("DELETE FROM backup_meta WHERE `key` = ?", listOf(key))
        if (value != null) sql.exec("INSERT INTO backup_meta (`key`, `value`) VALUES (?, ?)", listOf(key, value))
    }

    fun committedSnapshot(): String? = sql.string("SELECT value FROM backup_meta WHERE `key` = ?", listOf(KEY_COMMITTED))

    fun pendingPlan(): List<PhotoMove> = sql.string("SELECT value FROM backup_meta WHERE `key` = ?", listOf(KEY_PLAN))
        ?.let { runCatching { BackupFormat.json.decodeFromString(ListSerializer(PhotoMove.serializer()), it) }.getOrNull() }.orEmpty()

    /**
     * Moves the planned photos (already moved ones are skipped), re-sanitizing each one; a photo that fails is dropped
     * from its moment (the note stays). Then clears the commit mark and plan. Returns the photos written.
     */
    fun finishPhotos(plan: List<PhotoMove> = pendingPlan()): Int {
        var written = 0
        val root = attachmentsDir.canonicalFile
        for (p in plan) {
            if (!PHOTO_DEST.matches(p.dest)) continue
            val dest = File(root, p.dest)
            if (!dest.canonicalPath.startsWith(root.path + File.separator)) continue
            if (dest.isFile) continue
            val ok = runCatching {
                val clean = JpegSanitizer.strip(readVerified(p.sha, BackupFormat.MAX_PHOTO_BYTES)) ?: error("not a JPEG")
                dest.parentFile?.mkdirs()
                val tmp = File(dest.parentFile, dest.name + ".part")
                tmp.writeBytes(clean)
                if (!tmp.renameTo(dest)) error("rename")
            }.isSuccess
            if (ok) written++ else sql.exec("UPDATE moments SET photoPath = NULL WHERE id = ? AND photoPath = ?", listOf(p.momentId, p.dest))
        }
        sql.tx { setMeta(KEY_PLAN, null); setMeta(KEY_COMMITTED, null) }
        return written
    }

    /**
     * Start-up after a process death during a restore. The staging directory alone cannot tell a rolled-back
     * transaction from a committed one: the commit mark can. Same snapshot → finish the photos and return true;
     * otherwise the transaction was rolled back (nothing to keep) → false.
     */
    fun recover(stagedSnapshotId: String): Boolean {
        if (committedSnapshot() != stagedSnapshotId) return false
        finishPhotos()
        return true
    }

    companion object {
        const val KEY_COMMITTED = "restore_committed"
        const val KEY_PLAN = "restore_plan"
        private val SAMPLE_BY_USER: SqlRow = mapOf("origin" to VoiceSampleEntity.ORIGIN_USER, "sourceRecordingId" to null, "sourceSpeaker" to null)
        private val PHOTO_DEST = Regex("^[0-9]{1,19}/[0-9a-f-]{36}\\.jpg$")
        private val TERM_STATUSES = setOf(TermSuggestionEntity.STATUS_PENDING, TermSuggestionEntity.STATUS_ADDED, TermSuggestionEntity.STATUS_REJECTED)
        private val TERM_SOURCES = setOf(TermSuggestionEntity.SOURCE_EDIT, TermSuggestionEntity.SOURCE_REPLACE, TermSuggestionEntity.SOURCE_AI)
    }
}

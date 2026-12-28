package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.backup.BackupRows.str
import io.github.stopthinkingman.kirok.data.backup.BackupRows.with
import io.github.stopthinkingman.kirok.data.backup.BackupRows.without
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.VoiceSampleEntity
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** Content-addressed objects written while exporting (`<dir>/<sha256>`); the uploader / ZIP writer reads them back. */
class ObjectStaging(val dir: File) {
    init { dir.mkdirs() }

    fun file(sha: String): File {
        require(BackupFormat.isHash(sha))
        return File(dir, sha)
    }

    /** Stores [bytes] under their hash (written once; temp + rename). */
    fun put(bytes: ByteArray): Pair<String, Long> {
        val sha = BackupFormat.sha256(bytes)
        val f = file(sha)
        if (!f.exists() || f.length() != bytes.size.toLong()) {
            val tmp = File(dir, "$sha.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
        return sha to bytes.size.toLong()
    }

    fun has(sha: String) = BackupFormat.isHash(sha) && file(sha).isFile

    fun clear() { dir.listFiles()?.forEach { it.delete() } }
}

/** The audio a unit could carry (uploaded only after re-hashing the file, §6.1 ⑤). */
@Serializable
data class AudioCandidate(val sha256: String, val mediaUri: String, val sizeBytes: Long, val mime: String)

data class ExportedUnit(val recordingId: Long, val ref: UnitRef, val audio: AudioCandidate?)

/**
 * Builds unit / global objects (§2.2–2.4), one recording at a time: only one unit is in memory, the gzip bytes go to
 * [staging] named by their hash. Every encoded object is checked for the device's secrets before it is written
 * (§2.4 second line of defence): a hit aborts the whole export with [BackupException.SecretLeak].
 */
class BackupExporter(
    private val sql: BackupSql,
    private val staging: ObjectStaging,
    /** Resolves a `moments.photoPath` (relative to filesDir) to the private file; null = not ours / missing. */
    private val photoFile: (String) -> File?,
    private val secrets: List<String>,
    val includePhotos: Boolean,
    val includeVoice: Boolean = false,
) {
    /** Recordings that could not be read even column by column (reported, never silently dropped). */
    val failed = mutableListOf<Long>()

    fun recordingIds(): List<Long> = sql.query("SELECT id FROM recordings ORDER BY id").mapNotNull { (it["id"] as? Number)?.toLong() }

    fun exportUnit(id: Long): ExportedUnit? {
        val row = readRecording(id) ?: return null
        val raw = BackupRows.recording(BackupRows.toJson(row))
        val tombstone = raw.deletedAtMs != null
        // Deleted (also still in the undo window): only the purged shape, never the deleted content (§2.3, B6).
        val rec = if (!tombstone || RecordingDeleter.isPurged(raw)) raw else RecordingDeleter.purged(raw, raw.updatedAtMs)
        val photos = linkedSetOf<String>()
        val children = LinkedHashMap<String, List<JsonObject>>()
        if (!tombstone) {
            for (t in BackupTables.UNIT_CHILDREN) {
                val rows = sql.query("SELECT * FROM `$t` WHERE `recordingId` = ? ORDER BY rowid", listOf(id))
                children[t] = rows.map { r ->
                    var o = BackupRows.toJson(r).without(BackupTables.EXCLUDED_COLUMNS[t].orEmpty())
                    if (t == "moments") {
                        val sha = (r["photoPath"] as? String)?.takeIf { includePhotos }?.let(::stagePhoto)
                        if (sha != null) {
                            photos += sha
                            o = JsonObject(o + ("photo" to JsonPrimitive(sha)))
                        }
                    }
                    o
                }
            }
        }
        val unit = UnitObject(
            key = keyOf(rec),
            srcUri = rec.mediaUri,
            tombstone = tombstone,
            recording = recordingJson(rec),
            children = children,
        )
        val (sha, bytes) = stage(BackupFormat.json.encodeToString(UnitObject.serializer(), unit))
        val audio = rec.audioSha256?.takeIf { !tombstone && BackupFormat.isHash(it) }
            ?.let { AudioCandidate(it, rec.mediaUri, rec.sizeBytes, rec.mimeType) }
        return ExportedUnit(id, UnitRef(unit.key, sha, bytes, tombstone, null, photos.toList()), audio)
    }

    fun exportGlobals(settings: Map<String, JsonPrimitive>?): BackupGlobals {
        fun rows(kind: String, query: String, table: String): String? {
            val list = sql.query(query).map { BackupRows.toJson(it).without(BackupTables.EXCLUDED_COLUMNS[table].orEmpty()) }
            if (list.isEmpty()) return null
            return stage(BackupFormat.json.encodeToString(RowsObject.serializer(), RowsObject(kind, list))).first
        }
        val threads = sql.query("SELECT * FROM ask_threads ORDER BY id").map { t ->
            val tid = (t["id"] as Number).toLong()
            val messages = sql.query("SELECT * FROM ask_thread_messages WHERE threadId = ? ORDER BY id", listOf(tid))
            val ids = messages.map { (it["id"] as Number).toLong() }
            val sources = if (ids.isEmpty()) emptyList() else
                sql.query("SELECT * FROM ask_thread_sources WHERE messageId IN (${ids.joinToString(",")}) ORDER BY messageId, recordingId")
            val obj = AskThreadObject(thread = BackupRows.toJson(t), messages = messages.map(BackupRows::toJson), sources = sources.map(BackupRows::toJson))
            stage(BackupFormat.json.encodeToString(AskThreadObject.serializer(), obj)).first
        }
        return BackupGlobals(
            templates = rows("templates", "SELECT * FROM summary_templates ORDER BY id", "summary_templates"),
            glossary = rows("glossary", "SELECT * FROM glossary_terms ORDER BY id", "glossary_terms"),
            collections = rows("collections", "SELECT * FROM collections ORDER BY id", "collections"),
            sources = rows("sources", "SELECT * FROM watch_sources ORDER BY id", "watch_sources"),
            // Only confirmed (billed) rows: an open reservation means nothing on another device.
            ledger = rows("ledger", "SELECT * FROM cost_ledger WHERE interactionId IS NOT NULL ORDER BY id", "cost_ledger"),
            settings = settings?.let {
                stage(BackupFormat.json.encodeToString(SettingsObject.serializer(), SettingsObject(values = JsonObject(it)))).first
            },
            askThreads = threads,
            voice = if (includeVoice) exportVoice() else null,
            termSuggestions = rows("term_suggestions", "SELECT * FROM term_suggestions ORDER BY id", "term_suggestions"),
        )
    }

    /** Global voice profiles + samples (base64 vector blobs) as one compressed object. */
    private fun exportVoice(): String? {
        val profiles = sql.query("SELECT * FROM voice_profiles ORDER BY id").map(BackupRows::toJson)
        val samples = sql.query("SELECT * FROM voice_samples ORDER BY id").map { row ->
            val vector = row["vector"] as? ByteArray ?: ByteArray(0)
            BackupRows.toJson(row).with("vector" to java.util.Base64.getEncoder().encodeToString(vector))
        }
        if (profiles.isEmpty() && samples.isEmpty()) return null
        val (auto, user) = samples.partition { it.str("origin") == VoiceSampleEntity.ORIGIN_AUTO }
        return stage(
            BackupFormat.json.encodeToString(VoiceObject.serializer(), VoiceObject(profiles = profiles, samples = user, autoSamples = auto)),
        ).first
    }

    private fun stage(text: String): Pair<String, Long> {
        if (BackupSettingsPolicy.leaks(text, secrets)) throw BackupException.SecretLeak()
        return staging.put(BackupFormat.gzip(text))
    }

    private fun stagePhoto(path: String): String? {
        val f = photoFile(path)?.takeIf { it.isFile && it.length() in 1..BackupFormat.MAX_PHOTO_BYTES } ?: return null
        return runCatching { staging.put(f.readBytes()).first }.getOrNull()
    }

    private fun readRecording(id: Long): SqlRow? = runCatching { readRow(sql, id) }.getOrElse { failed += id; null }

    companion object {
        private val BIG = listOf("transcriptJson", "transcriptText", "summaryJson")
        private const val SLICE = 256_000L

        /**
         * `SELECT *` first; a row too large for one cursor window is read again with the big text columns in slices (§2.7).
         * Null: no such row. Throws when it cannot be read even so.
         */
        internal fun readRow(sql: BackupSql, id: Long): SqlRow? {
            val whole = runCatching { sql.query("SELECT * FROM recordings WHERE id = ?", listOf(id)) }
            whole.getOrNull()?.let { return it.firstOrNull() }
            val small = BackupRows.RECORDING_COLUMNS.filter { it !in BIG }
            val base = sql.query("SELECT ${small.joinToString(",") { "`$it`" }} FROM recordings WHERE id = ?", listOf(id)).firstOrNull()
                ?: return null
            val row = LinkedHashMap(base)
            for (c in BIG) {
                val sb = StringBuilder()
                var isNull = false
                var off = 1L
                while (true) {
                    val part = sql.query("SELECT substr(`$c`, ?, ?) AS p, `$c` IS NULL AS n FROM recordings WHERE id = ?", listOf(off, SLICE, id)).first()
                    if ((part["n"] as Number).toLong() == 1L) { isNull = true; break }
                    val s = part["p"] as? String ?: ""
                    sb.append(s)
                    if (s.length < SLICE) break
                    off += SLICE
                }
                row[c] = if (isNull) null else sb.toString()
            }
            return row
        }

        fun keyOf(r: RecordingEntity): String = r.audioSha256?.takeIf { it.isNotBlank() } ?: legacyKey(r.displayName, r.sizeBytes, r.durationMs, r.dateAddedSec)

        fun legacyKey(displayName: String, sizeBytes: Long, durationMs: Long, dateAddedSec: Long) =
            "legacy-" + BackupFormat.sha256("$displayName|$sizeBytes|$durationMs|$dateAddedSec".toByteArray())

        /** The recording row as exported: no run-time columns, no device URI (that one travels as `src_uri`). */
        fun recordingJson(r: RecordingEntity): JsonObject =
            BackupRows.recordingJson(r).without(BackupTables.EXCLUDED_COLUMNS.getValue("recordings") + "mediaUri")
    }
}

/**
 * `filesDir/backup/state.json` (§2.5): what the last PC backup uploaded per recording, so an incremental run only
 * re-serializes marked recordings. Missing or unreadable → everything is serialized again (uploads stay 0 for objects
 * the bridge already has).
 */
@Serializable
data class BackupState(
    val units: Map<String, UnitState> = emptyMap(),
    /** Audio whose file no longer matches its SHA: never uploaded again (§6.1 ⑤, R-25). */
    val audioMismatch: Set<String> = emptySet(),
    val lastFullMs: Long = 0,
    /** The photo setting the cached units were serialized with; null (older state) or different → all re-serialized. */
    val includePhotos: Boolean? = null,
) {
    @Serializable
    data class UnitState(val ref: UnitRef, val audio: AudioCandidate? = null)

    companion object {
        fun load(file: File): BackupState =
            runCatching { BackupFormat.json.decodeFromString(serializer(), file.readText()) }.getOrDefault(BackupState())

        fun save(file: File, state: BackupState) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(BackupFormat.json.encodeToString(serializer(), state))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }
}

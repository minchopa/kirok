package io.github.stopthinkingman.kirok.data.transcript

import io.github.stopthinkingman.kirok.voice.VoiceMatcher
import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Why an utterance's text changed (M2 guess lifecycle). */
enum class TextCause { USER_EDIT, REPLACE, REVERT, ACCEPT }

/**
 * Called inside the edit transaction, only for utterances whose effective TEXT changed (a speaker-only change does
 * not call it). A narrow callback so the editor never depends on the guess store.
 */
fun interface TextChangeHook {
    fun onTextChanged(recordingId: Long, wordStarts: Set<Int>, cause: TextCause)
}

/**
 * Overlay edits (§6.4). Every change bumps `recordings.transcriptRev` and rewrites `transcriptText` with the effective
 * body (FTS + text fallback see corrections). The original `transcriptJson` is never touched, and nothing here can
 * start a (paid) re-transcription: an edit that would empty the text is stored as "no edit" instead.
 *
 * Runs on [BackupSql] (Room's own connection in the app, sqlite-jdbc in JVM tests) so the same SQL is tested.
 */
class TranscriptEditor internal constructor(
    private val sql: BackupSql,
    private val clock: () -> Long = System::currentTimeMillis,
    private val hook: TextChangeHook? = null,
    private val io: CoroutineContext = EmptyCoroutineContext,
) {
    constructor(db: AppDatabase, clock: () -> Long = System::currentTimeMillis, hook: TextChangeHook? = null) :
        this(RoomBackupSql(db), clock, hook, Dispatchers.IO)

    private val json = Json { ignoreUnknownKeys = true }
    private val index = SearchIndexer(sql)

    /** Text correction of one utterance; null/blank or equal to the original removes the text part of the edit. */
    suspend fun setText(recordingId: Long, wordStart: Int, text: String?) = onIo {
        mutate(recordingId, TextCause.USER_EDIT) { t, edits ->
            val original = originalText(t, wordStart) ?: return@mutate edits
            val cur = edits[wordStart]
            val next = text?.trim()?.takeIf { it.isNotEmpty() && it != original }
            if (next == cur?.text) return@mutate edits // nothing changed: keep the row (and its origin) as it is
            put(edits, recordingId, wordStart, next, cur?.speaker, ORIGIN_USER)
        }
    }

    /** Speaker correction for utterances (one, or a run "이후 발화도 모두"); null = back to the original speaker. */
    suspend fun setSpeaker(recordingId: Long, wordStarts: List<Int>, speaker: String?) = onIo {
        mutate(recordingId, TextCause.USER_EDIT) { t, edits ->
            var e = edits
            val originals = t.utterances().associate { it.wordStart to it.speaker }
            for (ws in wordStarts) {
                if (ws !in originals) continue
                val sp = speaker?.trim()?.takeIf { it.isNotEmpty() && it != originals[ws] }
                // A speaker change keeps where the text correction came from.
                e = put(e, recordingId, ws, e[ws]?.text, sp, e[ws]?.origin ?: ORIGIN_USER)
            }
            e
        }
    }

    /** "원래대로". */
    suspend fun revert(recordingId: Long, wordStart: Int) = onIo {
        mutate(recordingId, TextCause.REVERT) { _, edits -> edits - wordStart }
    }

    /** Find & replace: one text edit per changed utterance. Returns the number of utterances changed. */
    suspend fun replaceAll(recordingId: Long, find: String, replace: String): Int = onIo {
        var changed = 0
        mutate(recordingId, TextCause.REPLACE) { t, edits ->
            val list = EffectiveTranscript.build(t, edits.values.toList())
            var e = edits
            for ((u, next) in EffectiveTranscript.replaceAll(list, find, replace)) {
                val original = originalText(t, u.wordStart)
                e = put(e, recordingId, u.wordStart, next.takeIf { it != original }, e[u.wordStart]?.speaker, ORIGIN_USER)
                changed++
            }
            e
        }
        changed
    }

    /** Accepted guesses: new texts of several utterances in ONE change (one `transcriptRev` step). */
    suspend fun applyTexts(recordingId: Long, texts: Map<Int, String>, origins: Map<Int, String>): Boolean =
        onIo { applyTextsNow(recordingId, texts, origins) }

    /** [applyTexts] inside the caller's transaction (GuessStore.accept). */
    internal fun applyTextsNow(recordingId: Long, texts: Map<Int, String>, origins: Map<Int, String>): Boolean =
        mutate(recordingId, TextCause.ACCEPT) { t, edits ->
            var e = edits
            for ((ws, text) in texts) {
                val original = originalText(t, ws) ?: continue
                val next = text.trim().takeIf { it.isNotEmpty() && it != original }
                e = put(e, recordingId, ws, next, e[ws]?.speaker, origins[ws] ?: ORIGIN_USER)
            }
            e
        }

    private suspend fun <T> onIo(block: () -> T): T = withContext(io) { block() }

    private fun originalText(t: Transcript, wordStart: Int): String? =
        if (wordStart == EffectiveTranscript.WHOLE) t.text.takeIf { t.words.isEmpty() }
        else t.utterances().firstOrNull { it.wordStart == wordStart }?.text

    private fun put(edits: Map<Int, TranscriptEditEntity>, recordingId: Long, ws: Int, text: String?, speaker: String?, origin: String): Map<Int, TranscriptEditEntity> =
        if (text == null && speaker == null) edits - ws
        else edits + (ws to TranscriptEditEntity(recordingId, ws, text, speaker, clock(), origin))

    /** Returns true when something was written. */
    private fun mutate(recordingId: Long, cause: TextCause, f: (Transcript, Map<Int, TranscriptEditEntity>) -> Map<Int, TranscriptEditEntity>): Boolean =
        sql.tx {
            val rec = sql.query("SELECT transcriptJson, transcriptText FROM recordings WHERE id = ?", listOf(recordingId)).firstOrNull()
                ?: return@tx false
            val t = (rec["transcriptJson"] as? String)?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
                ?: return@tx false // no original words → editing is hidden in the UI
            val before = edits(sql, recordingId)
            val after = f(t, before)
            if (after == before) return@tx false
            (before.keys - after.keys).forEach { sql.exec("DELETE FROM transcript_edits WHERE recordingId = ? AND wordStart = ?", listOf(recordingId, it)) }
            val assigned = after.values.filter { it.speaker != before[it.wordStart]?.speaker }.mapNotNull { it.speaker }.distinct()
            for (id in assigned) upsertAlias(recordingId, id)
            // The voice of a speaker that loses an utterance was computed with it: take back an automatic sample, and do
            // not enroll the stored voice under a name given later: that name computes it again. The row stays, because
            // taking a name back finds the sample it left by this vector.
            val spokenBy = EffectiveTranscript.build(t, before.values.toList()).associate { it.wordStart to it.speaker }
            EffectiveTranscript.build(t, after.values.toList()).filter { it.speaker != spokenBy[it.wordStart] }
                .mapNotNull { spokenBy[it.wordStart] }.distinct()
                .forEach {
                    sql.exec("DELETE FROM voice_samples WHERE origin = 'auto' AND sourceRecordingId = ? AND sourceSpeaker = ?", listOf(recordingId, it))
                    sql.exec("UPDATE speaker_voice SET decision = ? WHERE recordingId = ? AND speaker = ?", listOf(VoiceMatcher.DECISION_UNRELIABLE, recordingId, it))
                }
            after.values.filter { before[it.wordStart] != it }.forEach { upsertEdit(it) }
            val effBefore = EffectiveTranscript.build(t, before.values.toList()).associate { it.wordStart to it.text }
            val effAfter = EffectiveTranscript.build(t, after.values.toList())
            val body = EffectiveTranscript.plainText(effAfter).ifBlank { rec["transcriptText"] as? String }
            sql.exec(
                "UPDATE recordings SET transcriptText = ?, transcriptRev = transcriptRev + 1, updatedAtMs = ? WHERE id = ?",
                listOf(body, clock(), recordingId),
            )
            val textChanged = effAfter.filter { effBefore[it.wordStart] != it.text }.map { it.wordStart }.toSet()
            if (textChanged.isNotEmpty()) hook?.onTextChanged(recordingId, textChanged, cause)
            runBlocking { index.refresh(recordingId) }
            true
        }

    /** A row for a speaker that has none. Giving a speaker one more utterance says nothing about who it is: name, origin and profile stay. */
    private fun upsertAlias(recordingId: Long, speaker: String) = sql.exec(
        "INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId) VALUES (?, ?, '', 'user', NULL) ON CONFLICT(recordingId, speaker) DO NOTHING",
        listOf(recordingId, speaker),
    )

    private fun upsertEdit(e: TranscriptEditEntity) {
        val exists = sql.query("SELECT 1 AS x FROM transcript_edits WHERE recordingId = ? AND wordStart = ?", listOf(e.recordingId, e.wordStart)).isNotEmpty()
        if (exists) {
            sql.exec(
                "UPDATE transcript_edits SET text = ?, speaker = ?, updatedAtMs = ?, origin = ? WHERE recordingId = ? AND wordStart = ?",
                listOf(e.text, e.speaker, e.updatedAtMs, e.origin, e.recordingId, e.wordStart),
            )
        } else {
            sql.exec(
                "INSERT INTO transcript_edits (recordingId, wordStart, text, speaker, updatedAtMs, origin) VALUES (?, ?, ?, ?, ?, ?)",
                listOf(e.recordingId, e.wordStart, e.text, e.speaker, e.updatedAtMs, e.origin),
            )
        }
    }

    companion object {
        const val ORIGIN_USER = "user"
        const val ORIGIN_GLOSSARY = "glossary"
        const val ORIGIN_AI = "ai"
        val ORIGINS = setOf(ORIGIN_USER, ORIGIN_GLOSSARY, ORIGIN_AI)

        /** Unknown or missing origin (older rows, other app versions) reads as a user edit. */
        fun normalizeOrigin(v: String?): String = v?.takeIf { it in ORIGINS } ?: ORIGIN_USER

        internal fun edits(sql: BackupSql, recordingId: Long): Map<Int, TranscriptEditEntity> =
            sql.query("SELECT recordingId, wordStart, text, speaker, updatedAtMs, origin FROM transcript_edits WHERE recordingId = ? ORDER BY wordStart", listOf(recordingId))
                .map(::row).associateBy { it.wordStart }

        private fun row(r: SqlRow) = TranscriptEditEntity(
            recordingId = (r["recordingId"] as Number).toLong(),
            wordStart = (r["wordStart"] as Number).toInt(),
            text = r["text"] as? String,
            speaker = r["speaker"] as? String,
            updatedAtMs = (r["updatedAtMs"] as? Number)?.toLong() ?: 0L,
            origin = normalizeOrigin(r["origin"] as? String),
        )
    }
}

package io.github.stopthinkingman.kirok.data.transcript

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import kotlinx.serialization.json.Json

/**
 * Overlay edits (§6.4). Every change bumps `recordings.transcriptRev` and rewrites `transcriptText` with the effective
 * body (FTS + text fallback see corrections). The original `transcriptJson` is never touched, and nothing here can
 * start a (paid) re-transcription: an edit that would empty the text is stored as "no edit" instead.
 */
class TranscriptEditor(private val db: AppDatabase, private val clock: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Text correction of one utterance; null/blank or equal to the original removes the text part of the edit. */
    suspend fun setText(recordingId: Long, wordStart: Int, text: String?) = mutate(recordingId) { t, edits ->
        val original = originalText(t, wordStart) ?: return@mutate edits
        val cur = edits[wordStart]
        val next = text?.trim()?.takeIf { it.isNotEmpty() && it != original }
        put(edits, recordingId, wordStart, next, cur?.speaker)
    }

    /** Speaker correction for utterances (one, or a run "이후 발화도 모두"); null = back to the original speaker. */
    suspend fun setSpeaker(recordingId: Long, wordStarts: List<Int>, speaker: String?) = mutate(recordingId) { t, edits ->
        var e = edits
        val originals = t.utterances().associate { it.wordStart to it.speaker }
        for (ws in wordStarts) {
            if (ws !in originals) continue
            val sp = speaker?.trim()?.takeIf { it.isNotEmpty() && it != originals[ws] }
            e = put(e, recordingId, ws, e[ws]?.text, sp)
        }
        e
    }

    /** "원래대로". */
    suspend fun revert(recordingId: Long, wordStart: Int) = mutate(recordingId) { _, edits -> edits - wordStart }

    /** Find & replace: one text edit per changed utterance. Returns the number of utterances changed. */
    suspend fun replaceAll(recordingId: Long, find: String, replace: String): Int {
        var changed = 0
        mutate(recordingId) { t, edits ->
            val list = EffectiveTranscript.build(t, edits.values.toList())
            var e = edits
            for ((u, next) in EffectiveTranscript.replaceAll(list, find, replace)) {
                val original = originalText(t, u.wordStart)
                e = put(e, recordingId, u.wordStart, next.takeIf { it != original }, e[u.wordStart]?.speaker)
                changed++
            }
            e
        }
        return changed
    }

    private fun originalText(t: Transcript, wordStart: Int): String? =
        if (wordStart == EffectiveTranscript.WHOLE) t.text.takeIf { t.words.isEmpty() }
        else t.utterances().firstOrNull { it.wordStart == wordStart }?.text

    private fun put(edits: Map<Int, TranscriptEditEntity>, recordingId: Long, ws: Int, text: String?, speaker: String?): Map<Int, TranscriptEditEntity> =
        if (text == null && speaker == null) edits - ws
        else edits + (ws to TranscriptEditEntity(recordingId, ws, text, speaker, clock()))

    private suspend fun mutate(recordingId: Long, f: (Transcript, Map<Int, TranscriptEditEntity>) -> Map<Int, TranscriptEditEntity>) =
        db.withTransaction {
            val rec = db.recordings().get(recordingId) ?: return@withTransaction
            val t = rec.transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
                ?: return@withTransaction // no original words → editing is hidden in the UI
            val dao = db.transcriptEdits()
            val before = dao.list(recordingId).associateBy { it.wordStart }
            val after = f(t, before)
            if (after == before) return@withTransaction
            (before.keys - after.keys).forEach { dao.delete(recordingId, it) }
            val assigned = after.values.filter { it.speaker != before[it.wordStart]?.speaker }.mapNotNull { it.speaker }.distinct()
            if (assigned.isNotEmpty()) {
                val aliases = db.speakerAliases()
                val existing = aliases.list(recordingId).associateBy { it.speaker }
                assigned.forEach { id -> aliases.upsert(SpeakerAliasEntity(recordingId, id, existing[id]?.alias.orEmpty())) }
            }
            after.values.filter { before[it.wordStart] != it }.forEach { dao.upsert(it) }
            val body = EffectiveTranscript.plainText(EffectiveTranscript.build(t, after.values.toList())).ifBlank { rec.transcriptText }
            db.recordings().update(rec.copy(transcriptText = body, transcriptRev = rec.transcriptRev + 1, updatedAtMs = clock()))
        }
}

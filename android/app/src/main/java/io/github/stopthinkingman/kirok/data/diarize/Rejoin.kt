package io.github.stopthinkingman.kirok.data.diarize

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.guess.GuessRules
import io.github.stopthinkingman.kirok.data.guess.GuessStore
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.Utterance
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor

/**
 * Separating again moves the borders of utterances both ways, but corrections, polished text and guesses are stored by an
 * utterance's first word. Corrected utterances are never cut ([DiarizeApply]); one that is joined with a neighbour takes
 * its text along, so no correction is lost and no word is hidden. Runs inside the transaction that stores [new].
 */
internal class Rejoin(private val sql: BackupSql, private val guesses: GuessStore, private val id: Long, old: Transcript, private val new: Transcript, private val now: Long) {
    private val before = old.utterances()
    private val edits = TranscriptEditor.edits(sql, id)
    private val polished = sql.query("SELECT wordStart AS w, text AS t, sourceHash AS h FROM polished_utterances WHERE recordingId = ?", listOf(id))
        .associate { (it["w"] as Number).toInt() to (it["t"] as String to it["h"] as String) }

    fun run() {
        for (u in new.utterances()) {
            val parts = before.filter { it.wordStart < u.wordEnd && it.wordEnd > u.wordStart }
            if (parts.singleOrNull()?.let { it.wordStart == u.wordStart && it.wordEnd == u.wordEnd } == true) continue
            val text = correction(u, parts)
            polish(u, parts, text ?: u.text)
            for (p in parts) guesses.rejoined(id, p.wordStart, u.wordStart)
        }
    }

    private fun text(p: Utterance) = edits[p.wordStart]?.text?.takeIf { it.isNotBlank() }

    /** One text for the joined utterance, when a part of it was corrected. */
    private fun correction(u: Utterance, parts: List<Utterance>): String? {
        val corrected = parts.filter { text(it) != null }
        if (corrected.isEmpty()) return null
        val all = Transcript.joinWords(parts.map { p ->
            text(p) ?: Transcript.joinWords(new.words.subList(maxOf(p.wordStart, u.wordStart), minOf(p.wordEnd, u.wordEnd)).map { it.text })
        })
        val origin = corrected.map { edits.getValue(it.wordStart).origin }.distinct().singleOrNull() ?: TranscriptEditor.ORIGIN_USER
        for (p in corrected) sql.exec("DELETE FROM transcript_edits WHERE recordingId = ? AND wordStart = ?", listOf(id, p.wordStart))
        sql.exec(
            "INSERT INTO transcript_edits (recordingId, wordStart, text, speaker, updatedAtMs, origin) VALUES (?, ?, ?, NULL, ?, ?)",
            listOf(id, u.wordStart, all, now, origin),
        )
        return all
    }

    /** Kept when every part is whole and polished; otherwise the utterance counts as not polished yet. */
    private fun polish(u: Utterance, parts: List<Utterance>, text: String) {
        val whole = parts.all { it.wordStart >= u.wordStart && it.wordEnd <= u.wordEnd }
        val texts = parts.map { p -> polished[p.wordStart]?.takeIf { it.second == GuessRules.hash(text(p) ?: p.text) }?.first }
        for (p in parts) if (p.wordStart >= u.wordStart) sql.exec("DELETE FROM polished_utterances WHERE recordingId = ? AND wordStart = ?", listOf(id, p.wordStart))
        sql.exec("DELETE FROM polished_utterances WHERE recordingId = ? AND wordStart = ?", listOf(id, u.wordStart))
        if (whole && null !in texts) sql.exec(
            "INSERT INTO polished_utterances (recordingId, wordStart, text, sourceHash, createdAtMs) VALUES (?, ?, ?, ?, ?)",
            listOf(id, u.wordStart, Transcript.joinWords(texts.filterNotNull()), GuessRules.hash(text), now),
        )
    }
}

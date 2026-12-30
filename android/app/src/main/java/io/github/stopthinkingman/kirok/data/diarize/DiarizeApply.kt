package io.github.stopthinkingman.kirok.data.diarize

import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceStore
import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.largeText
import io.github.stopthinkingman.kirok.data.backup.string
import io.github.stopthinkingman.kirok.data.guess.GuessStore
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import io.github.stopthinkingman.kirok.network.stt.SplitJoin
import io.github.stopthinkingman.kirok.network.stt.ondevice.PostDiarizer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/**
 * Puts the speakers found on the device into a stored transcript. Only `words[].speaker` changes; what the user wrote,
 * named or assigned stays. Everything is read again and written in one transaction, because the user may have edited,
 * renamed or deleted during the minutes the separation took.
 */
class DiarizeApply(
    private val sql: BackupSql,
    private val jobs: DiarizeJobs,
    private val guesses: GuessStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val index = SearchIndexer(sql)

    sealed interface Result {
        /** [speakers]: how many people the transcript has now. */
        data class Applied(val speakers: Int) : Result
        data class Dropped(val reason: DiarizeReason) : Result
        /** The run is no longer the current one, or the recording is deleted: nothing was written. */
        data object Stale : Result
    }

    /** [found]: a label for each word, in word order. */
    fun apply(run: DiarizeJobs.Run, found: List<String?>): Result = sql.tx {
        val id = run.recordingId
        val job = jobs.current(run) ?: return@tx Result.Stale
        val rec = sql.query("SELECT transcriptRev, deletedAtMs FROM recordings WHERE id = ?", listOf(id)).firstOrNull()
        if (rec == null || rec["deletedAtMs"] != null) return@tx Result.Stale
        val summaryJson = sql.largeText(id, "summaryJson")
        val old = sql.largeText(id, "transcriptJson")?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() }
        val again = run.people > 0
        if (old == null || !(if (again) PostDiarizer.again(old) else !old.diarized) || found.size != old.words.size || TranscriptKey.of(old) != job.transcriptKey) {
            return@tx drop(run, DiarizeReason.TRANSCRIPT_CHANGED)
        }
        if ((!run.manual || again) && hasUserSpeakers(sql, id)) return@tx drop(run, DiarizeReason.HAS_NAMES)
        if (found.all { it == null }) return@tx drop(run, DiarizeReason.NO_SPEAKERS)

        val new = relabel(old, found, if (again) corrected(id) else wholeUtterances(id), usedLabels(sql, id, old))
            .let { if (again) it.copy(colors = colors(old, it)) else it }
        val rev = (rec["transcriptRev"] as Number).toInt() + 1
        val now = clock()
        val shift = EvidenceShift.map(old.utterances().map { it.wordStart }, new.utterances().map { it.wordStart }, joined = again)
        if (again) forgetSpeakers(id)
        sql.exec(
            "UPDATE recordings SET transcriptJson = ?, diarized = 1, transcriptRev = ?, summaryJson = ?, updatedAtMs = ? WHERE id = ?",
            listOf(
                json.encodeToString(Transcript.serializer(), new), rev,
                shift?.let { EvidenceShift.apply(summaryJson, it) } ?: summaryJson, now, id,
            ),
        )
        if (shift != null) for (r in sql.query("SELECT id, resultJson FROM summaries WHERE recordingId = ? AND resultJson IS NOT NULL", listOf(id))) {
            EvidenceShift.apply(r["resultJson"] as? String, shift)?.let { sql.exec("UPDATE summaries SET resultJson = ? WHERE id = ?", listOf(it, r["id"])) }
        }
        if (again) Rejoin(sql, guesses, id, old, new, now).run()
        guesses.refreshNow(id, null)
        jobs.settle(run, DiarizeState.DONE, speakersRev = rev)
        runBlocking { index.refresh(id) }
        Result.Applied(new.speakers.size)
    }

    private fun drop(run: DiarizeJobs.Run, reason: DiarizeReason): Result {
        jobs.settle(run, DiarizeState.SKIPPED, reason)
        return Result.Dropped(reason)
    }

    /**
     * Utterances (first word) that keep one speaker, because something is stored for the utterance as a whole: a
     * correction of its text or speaker, its polished text, a guess the user decided or asked the AI for. Cut in two,
     * the correction would stay with the first part and the original text would show up again behind it.
     *
     * Undecided glossary guesses do not count: the app makes them for any utterance by itself, and makes them again.
     */
    private fun wholeUtterances(id: Long): Set<Int> = sql.query(
        "SELECT wordStart AS w FROM transcript_edits WHERE recordingId = ? UNION SELECT wordStart FROM polished_utterances WHERE recordingId = ?",
        listOf(id, id),
    ).map { (it["w"] as Number).toInt() }.toSet() + guesses.fixedUtterances(id)

    /** Separated again: only what the user wrote keeps its utterance whole. Polished text and open guesses can be made again. */
    private fun corrected(id: Long): Set<Int> =
        sql.query("SELECT wordStart AS w FROM transcript_edits WHERE recordingId = ?", listOf(id)).map { (it["w"] as Number).toInt() }.toSet()

    /** The names, voices and automatic samples of the speakers there were. The user named none of them ([hasUserSpeakers]). */
    private fun forgetSpeakers(id: Long) {
        sql.exec("DELETE FROM voice_samples WHERE origin = 'auto' AND sourceRecordingId = ?", listOf(id))
        sql.exec("DELETE FROM speaker_voice WHERE recordingId = ?", listOf(id))
        sql.exec("DELETE FROM speaker_aliases WHERE recordingId = ?", listOf(id))
    }

    companion object {
        /**
         * Speakers the user assigned or named: only the button may separate such a recording, and nothing separates it again.
         *
         * What a name looks like says nothing ("화자 A" may be the user's own word); who gave it is stored with it
         * ([io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity.byApp]). A name found by voice counts as the app's
         * only as long as its profile is there to find it again. In doubt it is the user's.
         */
        fun hasUserSpeakers(sql: BackupSql, recordingId: Long): Boolean = assignedByUser(sql, recordingId) || namedByUser(sql, recordingId)

        fun assignedByUser(sql: BackupSql, recordingId: Long): Boolean =
            sql.string("SELECT 1 FROM transcript_edits WHERE recordingId = ? AND TRIM(COALESCE(speaker, '')) <> '' LIMIT 1", listOf(recordingId)) != null

        fun namedByUser(sql: BackupSql, recordingId: Long): Boolean =
            sql.string("SELECT 1 FROM speaker_aliases WHERE recordingId = ? AND TRIM(alias) <> '' AND NOT ($BY_APP) LIMIT 1", listOf(recordingId)) != null

        /** Speakers whose name the app found by voice, with nothing of the user behind it (see [hasUserSpeakers]). */
        fun foundByVoice(sql: BackupSql, recordingId: Long): Set<String> =
            sql.query("SELECT speaker FROM speaker_aliases WHERE recordingId = ? AND TRIM(alias) <> '' AND origin = 'voice' AND ($BY_APP)", listOf(recordingId))
                .mapTo(mutableSetOf()) { it["speaker"] as String }

        private const val BY_APP = "origin = 'ai' OR (byApp = 1 AND profileId IS NOT NULL)"

        /** Every label something is stored under. */
        fun usedLabels(sql: BackupSql, recordingId: Long, t: Transcript?): Set<String> = sql.query(
            "SELECT speaker AS s FROM speaker_aliases WHERE recordingId = ? UNION SELECT speaker FROM speaker_voice WHERE recordingId = ? " +
                "UNION SELECT speaker FROM transcript_edits WHERE recordingId = ? AND speaker IS NOT NULL",
            listOf(recordingId, recordingId, recordingId),
        ).mapNotNull { it["s"] as? String }.toSet() + t?.speakers.orEmpty()

        /**
         * The colors after separating again. The labels are new, but most people were there before: each takes the color of
         * the earlier speaker it shares the most time with, the longest first, and every color once. (Names cannot tell:
         * they are found again from the voices later, and most speakers have none.)
         */
        internal fun colors(old: Transcript, new: Transcript): Map<String, Int> {
            val before = old.colorsOf(old.speakers)
            val shared = LinkedHashMap<Pair<String, String>, Long>()
            for ((o, n) in old.words.zip(new.words)) if (o.speaker != null && n.speaker != null) {
                shared.merge(o.speaker to n.speaker, (n.endMs - n.startMs).coerceAtLeast(1L), Long::plus)
            }
            val out = mutableMapOf<String, Int>()
            for ((pair, _) in shared.entries.sortedByDescending { it.value }) {
                val color = before.getValue(pair.first)
                if (pair.second !in out && color !in out.values) out[pair.second] = color
            }
            return new.copy(colors = out).colorsOf(new.speakers)
        }

        internal fun relabel(t: Transcript, found: List<String?>, whole: Set<Int>, used: Set<String>): Transcript {
            // What the app wrote in itself (a part without sound) is said by nobody.
            val labels = found.mapIndexedTo(mutableListOf()) { i, l -> l.takeUnless { SplitJoin.isNote(t.words[i].text) } }
            for (u in t.utterances()) if (u.wordStart in whole) {
                val time = LinkedHashMap<String?, Long>()
                for (i in u.wordStart until u.wordEnd) time.merge(found[i], (t.words[i].endMs - t.words[i].startMs).coerceAtLeast(1L), Long::plus)
                val most = time.filterKeys { it != null }.maxByOrNull { it.value }?.key
                for (i in u.wordStart until u.wordEnd) labels[i] = most
            }
            val first = SpeakerIds.firstFree(used)
            val names = labels.filterNotNull().distinct().withIndex().associate { (i, l) -> l to "speaker_${first + i}" }
            return t.copy(
                words = t.words.mapIndexed { i, w -> w.copy(speaker = labels[i]?.let(names::getValue)) },
                diarized = true, diarizeNote = null, diarizedBy = Transcript.BY_DEVICE,
            )
        }
    }
}

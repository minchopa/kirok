package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.SuspendTx
import io.github.stopthinkingman.kirok.data.diarize.DiarizeApply
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.data.diarize.DiarizeState
import io.github.stopthinkingman.kirok.data.diarize.TranscriptKey
import io.github.stopthinkingman.kirok.data.guess.GuessStore
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.summaries.SummaryStart
import kotlinx.serialization.json.Json

/** One recording with a transcript that has word times and no speakers, on real SQLite, with the app's own stores. */
internal class SeparationDb : AutoCloseable {
    val db = BackupTestDb()
    var now = 1_000_000L
    val jobs = DiarizeJobs(db) { now }
    val guesses = GuessStore(db, { now })
    val apply = DiarizeApply(db, jobs, guesses) { now }

    val tx = object : SuspendTx {
        override suspend fun <T> run(block: suspend () -> T): T {
            if (!db.c.autoCommit) return block()
            db.c.autoCommit = false
            try { return block().also { db.c.commit() } } catch (e: Throwable) { db.c.rollback(); throw e } finally { db.c.autoCommit = true }
        }
    }

    /** Twelve words, one a second, in three utterances (a pause of 5 s after every fourth word). */
    val plain = Transcript(
        (0 until 12).joinToString(" ") { "말$it" },
        (0 until 12).map { i -> val at = i * 1_000L + (i / 4) * 5_000L; TranscriptWord("말$i", at, at + 800) },
        engine = "gemini-transcribe",
    )

    fun recording(id: Long, state: String = "SUMMARY_PENDING", t: Transcript = plain) {
        BackupSamples.recording(db, id, state = state)
        db.exec("UPDATE recordings SET transcriptJson = ?, transcriptText = ?, summaryText = NULL WHERE id = ?", listOf(json(t), t.text, id))
    }

    /** [holdUntilMs]: as a version before v0.11.2 left it, with the summary waiting for the speakers. */
    fun queue(id: Long, holdUntilMs: Long? = null) {
        jobs.put(id, TranscriptKey.of(plain), DiarizeState.QUEUED)
        if (holdUntilMs != null) db.exec("UPDATE diarize_jobs SET holdSummary = 1, holdUntilMs = ? WHERE recordingId = ?", listOf(holdUntilMs, id))
    }
    fun json(t: Transcript) = Json.encodeToString(Transcript.serializer(), t)
    fun transcript(id: Long): Transcript =
        Json.decodeFromString(Transcript.serializer(), db.query("SELECT transcriptJson AS t FROM recordings WHERE id = ?", listOf(id)).single()["t"] as String)
    fun rev(id: Long) = db.count("SELECT transcriptRev FROM recordings WHERE id = ?", id)
    fun state(id: Long) = db.query("SELECT state AS s FROM recordings WHERE id = ?", listOf(id)).single()["s"] as String
    fun job(id: Long) = jobs.get(id)!!
    fun edit(id: Long, wordStart: Int, text: String? = null, speaker: String? = null) =
        db.exec("INSERT INTO transcript_edits (recordingId, wordStart, text, speaker, updatedAtMs) VALUES (?, ?, ?, ?, 1)", listOf(id, wordStart, text, speaker))
    fun alias(id: Long, speaker: String, name: String, origin: String = "user") =
        db.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, byApp) VALUES (?, ?, ?, ?, ?)", listOf(id, speaker, name, origin, if (origin == "user") 0 else 1))

    val summaryEnv = SummaryEnv()
    val summaries = SummaryStart(jobs, tx, summaryEnv)

    inner class SummaryEnv : SummaryStart.Env {
        var bridge = true
        var failExtras = false
        var dieBeforeEnqueue = false
        val enqueued = mutableListOf<Pair<Long, Boolean>>()
        var pendingPasses = 0
        val extras = mutableListOf<Long>()
        val told = mutableListOf<Long>()

        override suspend fun bridgeReady() = bridge
        override suspend fun state(id: Long) =
            db.query("SELECT state AS s FROM recordings WHERE id = ? AND deletedAtMs IS NULL", listOf(id)).singleOrNull()?.let { RecordingState.valueOf(it["s"] as String) }
        override suspend fun setPending(id: Long, reason: String) =
            db.exec("UPDATE recordings SET state = 'SUMMARY_PENDING', stateReason = ? WHERE id = ?", listOf(reason, id))
        override suspend fun createExtras(id: Long) {
            if (failExtras) error("extras")
            extras += id
        }
        override fun enqueue(id: Long, manual: Boolean) {
            if (dieBeforeEnqueue) error("process died")
            enqueued += id to manual
        }
        override fun enqueuePending() { pendingPasses++ }
        override suspend fun notifyNoBridge(id: Long) { told += id }
    }

    override fun close() = db.close()
}

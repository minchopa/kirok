package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.IngestSamples.INSTALL
import io.github.stopthinkingman.kirok.IngestSamples.ms
import io.github.stopthinkingman.kirok.IngestSamples.settings
import io.github.stopthinkingman.kirok.IngestSamples.source
import io.github.stopthinkingman.kirok.data.ask.CrossAsk
import io.github.stopthinkingman.kirok.data.db.AskMessageEntity
import io.github.stopthinkingman.kirok.data.db.AskThreadMessageEntity
import io.github.stopthinkingman.kirok.data.db.DbGuards
import io.github.stopthinkingman.kirok.data.db.ScanLedgerEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.recorder.FinalizeFlow
import io.github.stopthinkingman.kirok.worker.IngestCandidate
import io.github.stopthinkingman.kirok.worker.IngestEngine
import io.github.stopthinkingman.kirok.worker.IngestPreview
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.sql.DriverManager
import java.time.ZoneOffset

/** Regression tests for the four P1 findings of independent review 1/3. */
class RedTeamP1Test {
    private val cutoff = INSTALL + 86_400_000L
    private val path = "Recordings/Voice Recorder/"
    private val tree = "content://com.android.externalstorage.documents/tree/primary%3ARecordings%2FVoice%20Recorder"

    private fun engine(port: FakeIngestPort, probe: FakeProbe = FakeProbe()) = IngestEngine(port, probe, ZoneOffset.UTC)

    private fun safTwin(of: IngestCandidate, docName: String = of.displayName, modified: Long? = of.modifiedMs ?: of.dateAddedMs) = IngestCandidate(
        uri = "$tree/document/primary%3ARecordings%2FVoice%20Recorder%2F${docName.hashCode()}", displayName = docName,
        relativePath = path, volume = "external_primary", mimeType = "audio/mp4", sizeBytes = of.sizeBytes, durationMs = 0,
        dateAddedMs = null, modifiedMs = modified, fromSaf = true,
    )

    // ---- 1. Same audio found by MediaStore and SAF in one scan → one row, one paid job
    @Test fun `same audio via MediaStore and SAF in one scan is queued once`() = runBlocking {
        val src = source(1, path, cutoff).copy(treeUri = tree)
        val port = FakeIngestPort(listOf(src), settings)
        val a = ms(1, "음성 001.m4a", path, cutoff + 5_000)
        // A different name (renamed copy) so the location check cannot catch it: only the SHA can.
        val twin = safTwin(a, docName = "음성 001 (1).m4a", modified = cutoff + 5_000)
        val r = engine(port, FakeProbe(shaOf = { "same-audio" })).run(listOf(a, twin))
        assertEquals(1, r.queued)
        assertEquals(1, port.inserts)
        assertEquals(1, port.rows.values.count { it.state == RecordingState.QUEUED })
        assertEquals(ScanLedgerEntity.VERDICT_DUPLICATE, port.ledgerRows[twin.uri]?.verdict)
    }

    @Test fun `database refuses a second recording row with the same audio SHA`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            val schema = Json.parseToJsonElement(File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase/3.json").readText()).jsonObject["database"]!!.jsonObject
            val recordings = schema["entities"]!!.jsonArray.map { it.jsonObject }.first { it["tableName"]!!.jsonPrimitive.content == "recordings" }
            db.createStatement().use { it.execute(recordings["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", "recordings")) }
            DbGuards.STATEMENTS.forEach { sql -> db.createStatement().use { it.execute(sql) } }
            DbGuards.STATEMENTS.forEach { sql -> db.createStatement().use { it.execute(sql) } } // idempotent on every open
            fun insert(uri: String, sha: String?): Int = db.prepareStatement(
                "INSERT OR IGNORE INTO recordings (mediaUri, displayName, mimeType, source, sizeBytes, durationMs, dateAddedSec, state, autoEligible, " +
                    "summaryTemplate, todoCount, diarized, attempts, costMicros, createdAtMs, updatedAtMs, starred, titleEdited, transcriptRev, askExcluded, audioSha256) " +
                    "VALUES (?, 'n', 'audio/mp4', 'VOICE', 1, 1, 0, 'QUEUED', 1, 'AUTO', 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, ?)",
            ).use { st -> st.setString(1, uri); st.setString(2, sha); st.executeUpdate() }
            assertEquals(1, insert("content://media/external/audio/media/1", "abc"))
            assertEquals(0, insert("content://saf/doc/1", "abc")) // same audio, other URI → ignored
            assertEquals(1, insert("content://media/external/audio/media/2", null)) // not hashed yet → allowed
            assertEquals(1, insert("content://media/external/audio/media/3", null))
            assertEquals(1, insert("content://media/external/audio/media/4", "def"))
            db.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM recordings WHERE audioSha256 = 'abc'").use { it.next(); assertEquals(1, it.getInt(1)) }
            }
        }
    }

    // ---- 2. Past files the confirmation sheet did not show are never auto-transcribed
    @Test fun `unapproved backfill found later by SAF is held, approved one is queued`() = runBlocking {
        val now = cutoff + 30 * 86_400_000L
        val shown = ms(1, "음성 001.m4a", path, cutoff + 5_000)
        val hidden = safTwin(ms(2, "음성 002.m4a", path, cutoff + 6_000)) // unindexed: only the SAF walk sees it
        val approved = IngestEngine.encodeApproved(listOf("content://media/external/audio/media/1"))
        val src = source(1, path, cutoff).copy(treeUri = tree, cutoffConfirmedAtMs = now - 1_000, approvedUrisJson = approved)
        val port = FakeIngestPort(listOf(src), settings)
        val r = engine(port).run(listOf(shown, hidden), nowMs = now)
        assertEquals(1, r.queued)
        val held = port.rows.values.single { it.mediaUri == hidden.uri }
        assertEquals(RecordingState.DETECTED, held.state)
        assertFalse(held.autoEligible)
        assertEquals(IngestEngine.UNAPPROVED_BACKFILL_REASON, held.stateReason)
        // A recording made after the confirmation is a normal new recording.
        val fresh = engine(port).run(listOf(ms(3, "음성 003.m4a", path, now + 1_000)), nowMs = now + 2_000)
        assertEquals(1, fresh.queued)
    }

    @Test fun `list-only confirmation never auto-queues any past file`() = runBlocking {
        val now = cutoff + 30 * 86_400_000L
        val src = source(1, path, cutoff).copy(
            treeUri = tree, cutoffConfirmedAtMs = now - 1_000, approvedListOnly = true,
            approvedUrisJson = IngestEngine.encodeApproved(listOf("content://media/external/audio/media/1")),
        )
        val port = FakeIngestPort(listOf(src), settings)
        val r = engine(port).run(listOf(ms(1, "음성 001.m4a", path, cutoff + 5_000), safTwin(ms(2, "음성 002.m4a", path, cutoff + 6_000))), nowMs = now)
        assertEquals(0, r.queued)
        assertTrue(port.rows.values.all { !it.autoEligible && it.state == RecordingState.DETECTED })
    }

    @Test fun `preview merges MediaStore and SAF-only files, one entry per file`() {
        val a = ms(1, "음성 001.m4a", path, cutoff + 5_000)
        val sameFile = safTwin(a)
        val safOnly = safTwin(ms(2, "음성 002.m4a", path, cutoff + 6_000))
        val merged = IngestPreview.merge(listOf(a), listOf(sameFile, safOnly))
        assertEquals(listOf(a.uri, safOnly.uri), merged.map { it.uri })
    }

    // ---- 3. Answers from excluded/deleted recordings are not re-sent; follow-ups inherit sources
    @Test fun `follow-up history drops answers built from excluded recordings and inherits the rest`() {
        fun m(id: Long, role: String, text: String) = AskThreadMessageEntity(id = id, threadId = 1, role = role, text = text)
        val msgs = listOf(
            m(1, AskMessageEntity.ROLE_USER, "A사 일정?"), m(2, AskMessageEntity.ROLE_ASSISTANT, "A사 비밀 답변"),
            m(3, AskMessageEntity.ROLE_USER, "B사 일정?"), m(4, AskMessageEntity.ROLE_ASSISTANT, "B사 답변"),
        )
        val sources = mapOf(2L to listOf(10L, 11L), 4L to listOf(20L))
        val excluded = setOf(11L)
        val h = CrossAsk.history(msgs, { sources[it].orEmpty() }, { it !in excluded }, maxPairs = 6, maxText = 2000)
        assertEquals(listOf("B사 일정?", "B사 답변"), h.turns.map { it.text })
        assertTrue(h.turns.none { "A사" in it.text })
        assertEquals(setOf(20L), h.inherited)
        // Nothing excluded: everything is kept and every source is inherited.
        val all = CrossAsk.history(msgs, { sources[it].orEmpty() }, { true }, 6, 2000)
        assertEquals(4, all.turns.size)
        assertEquals(setOf(10L, 11L, 20L), all.inherited)
        // Window: only the last pair is sent, and only its sources are inherited.
        assertEquals(setOf(20L), CrossAsk.history(msgs, { sources[it].orEmpty() }, { true }, 1, 2000).inherited)
    }

    // ---- 4. The .part original is kept until mux stop AND a 1-row publish both succeeded
    private class FakeSteps(
        override var pendingUri: String? = null,
        val muxResult: () -> Long = { 100 },
        val publishResult: () -> Int = { 1 },
        val existing: FinalizeFlow.Existing? = null,
        val deadUri: String? = null,
    ) : FinalizeFlow.Steps {
        val log = mutableListOf<String>()
        var partDeleted = false
        override suspend fun existingRow(uri: String) = existing
        override fun partExists() = !partDeleted
        override fun mux(): Long = muxResult().also { log += "mux" }
        override fun deletePending(uri: String) { log += "deletePending" }
        override suspend fun createPending() = "content://media/external_primary/audio/media/9".also { pendingUri = it; log += "create" }
        override fun writeAndHash(uri: String): String {
            if (uri == deadUri) throw java.io.FileNotFoundException(uri)
            return "sha".also { log += "write" }
        }
        override suspend fun insertRow(uri: String, sha: String, durationMs: Long) = 5L.also { log += "insert" }
        override fun publish(uri: String) = publishResult().also { log += "publish=$it" }
        override suspend fun queueOrSkip(id: Long, durationMs: Long) { log += "queue" }
        override suspend fun finish(recordingId: Long?, durationMs: Long) { partDeleted = true; log += "finish" }
        override suspend fun keep() { log += "keep" }
    }

    private fun incomplete(steps: FakeSteps) = runBlocking {
        try { FinalizeFlow.run(steps); fail("expected Incomplete") } catch (_: FinalizeFlow.Incomplete) {}
        assertFalse("the .part must survive", steps.partDeleted)
        assertTrue("keep" in steps.log)
        assertFalse("finish" in steps.log)
    }

    @Test fun `a vanished pending item is replaced by a new one`() {
        val steps = FakeSteps(pendingUri = "content://x/1", deadUri = "content://x/1")
        assertEquals(5L, runBlocking { FinalizeFlow.run(steps) }.recordingId)
        assertEquals(listOf("mux", "deletePending", "create", "write", "insert", "publish=1", "queue", "finish"), steps.log)
        // A new item that cannot be written (storage full) still keeps the .part.
        incomplete(FakeSteps(deadUri = "content://media/external_primary/audio/media/9"))
    }

    @Test fun `muxer stop failure keeps the part file and the session`() {
        val steps = FakeSteps(muxResult = { throw IllegalStateException("MediaMuxer.stop failed") })
        incomplete(steps)
        assertFalse("publish=1" in steps.log)
    }

    @Test fun `publish updating zero rows or throwing keeps the part file`() {
        incomplete(FakeSteps(publishResult = { 0 }))
        incomplete(FakeSteps(publishResult = { throw SecurityException("no access") }))
        incomplete(FakeSteps(publishResult = { 2 }))
        // Recovery path (row already inserted): same rule.
        val again = FakeSteps(pendingUri = "content://x/1", publishResult = { 0 }, existing = FinalizeFlow.Existing(5, 1000, detected = true))
        incomplete(again)
        assertFalse("queue" in again.log)
    }

    @Test fun `successful finalize publishes before releasing the part`() = runBlocking {
        val steps = FakeSteps()
        val out = FinalizeFlow.run(steps)
        assertEquals(5L, out.recordingId)
        assertEquals(listOf("mux", "create", "write", "insert", "publish=1", "queue", "finish"), steps.log)
        assertTrue(steps.partDeleted)
        // Recovery after a crash between insert and publish: publish, then queue decision, then release.
        val rec = FakeSteps(pendingUri = "content://x/1", existing = FinalizeFlow.Existing(7, 1000, detected = true))
        assertEquals(7L, FinalizeFlow.run(rec).recordingId)
        assertEquals(listOf("publish=1", "queue", "finish"), rec.log)
        assertNull(FinalizeFlow.run(FakeSteps(muxResult = { 0 })).recordingId) // nothing recorded: no file, no row
    }
}

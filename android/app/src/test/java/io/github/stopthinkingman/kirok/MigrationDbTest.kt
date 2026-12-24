package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.DbMigrations
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes MIGRATION_1_2 + MIGRATION_2_3 on a real SQLite engine (sqlite-jdbc) and compares the result with a
 * database created fresh from `schemas/…/7.json`: same columns (type, NOT NULL, default, PK), indices and
 * foreign keys for every table, and the data migration (`INSERT … SELECT` into summaries, FTS rebuild) works on
 * realistic rows. The device-side MigrationTestHelper test (androidTest) covers Room's own validation.
 */
class MigrationDbTest {
    private lateinit var migrated: Connection
    private lateinit var fresh: Connection

    private fun schema(v: Int) = Json.parseToJsonElement(
        File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase/$v.json").readText(),
    ).jsonObject["database"]!!.jsonObject

    private fun create(c: Connection, v: Int) {
        c.createStatement().use { st ->
            for (e in schema(v)["entities"]!!.jsonArray.map { it.jsonObject }) {
                val t = e["tableName"]!!.jsonPrimitive.content
                st.execute(e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", t))
                e["indices"]?.jsonArray?.forEach { st.execute(it.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", t)) }
            }
        }
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }
    private fun Connection.rows(sql: String): List<List<Any?>> = createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            val n = rs.metaData.columnCount
            buildList { while (rs.next()) add((1..n).map { rs.getObject(it) }) }
        }
    }

    @Before
    fun setUp() {
        migrated = DriverManager.getConnection("jdbc:sqlite::memory:")
        fresh = DriverManager.getConnection("jdbc:sqlite::memory:")
        migrated.exec("PRAGMA foreign_keys = ON")
        create(migrated, 1)
        // v1 rows: a summarized meeting, a summarized (to be deleted) call, a pending recording.
        migrated.exec(
            "INSERT INTO recordings (id, mediaUri, displayName, relativePath, mimeType, source, sizeBytes, durationMs, dateAddedSec, " +
                "audioSha256, state, autoEligible, type, summaryTemplate, summaryProvider, summaryJson, summaryText, summaryFirstLine, todoCount, " +
                "transcriptText, diarized, attempts, costMicros, createdAtMs, updatedAtMs) VALUES " +
                "(1, 'content://media/external/audio/media/11', 'Voice 001.m4a', 'Recordings/Voice Recorder/', 'audio/mp4', 'VOICE', 10, 60000, 1700000000, " +
                "'sha1', 'DONE', 1, 'MEETING', 'AUTO', NULL, '{\"title\":\"주간\"}', '주간 회의 견적 정리', '견적', 2, '견적서를 보내 주세요', 1, 0, 0, 1, 1700000001000), " +
                "(2, 'content://media/external/audio/media/12', 'Call.m4a', 'Recordings/Call/', 'audio/mp4', 'CALL', 10, 60000, 1700000000, " +
                "'sha2', 'DONE', 1, 'CALL', 'CALL', 'claude', '{\"title\":\"통화\"}', '통화 요약', '통화', 1, 't', 0, 0, 0, 1, 1700000002000), " +
                "(3, 'content://media/external/audio/media/13', 'Voice 002.m4a', 'Recordings/Voice Recorder/', 'audio/mp4', 'VOICE', 10, 60000, 1700000000, " +
                "'sha3', 'QUEUED', 1, NULL, 'AUTO', NULL, NULL, NULL, NULL, 0, NULL, 0, 0, 0, 1, 1)",
        )
        DbMigrations.V1_TO_V2.forEach { migrated.exec(it) }
        migrated.exec("UPDATE recordings SET deletedAtMs = 5, userNote = '메모' WHERE id = 2")
        migrated.exec("INSERT INTO highlights (recordingId, startMs, endMs, text, createdAtMs) VALUES (1, 0, 10, 'h', 1)")
        DbMigrations.V2_TO_V3.forEach { migrated.exec(it) }
        migrated.exec("INSERT INTO speaker_aliases VALUES (1, 'spk0', '나')")
        migrated.exec(io.github.stopthinkingman.kirok.data.db.AppDatabase.ADD_ORIGIN)
        assertEquals("user", migrated.rows("SELECT origin FROM speaker_aliases").single()[0])
        io.github.stopthinkingman.kirok.data.db.DbMigrationsV5.STATEMENTS.forEach { migrated.exec(it) }
        assertEquals(null, migrated.rows("SELECT profileId FROM speaker_aliases").single()[0])
        // v5 data: a corrected utterance (text + speaker) and a whole-text correction, then MIGRATION_5_6.
        migrated.exec("UPDATE recordings SET transcriptJson = '{\"text\":\"견적서를 보내 주세요\"}', transcriptRev = 2 WHERE id = 3")
        migrated.exec("INSERT INTO transcript_edits (recordingId, wordStart, text, speaker, updatedAtMs) VALUES (1, 0, '견적서를 보내 주세요.', 'spk1', 7)")
        migrated.exec("INSERT INTO transcript_edits (recordingId, wordStart, text, speaker, updatedAtMs) VALUES (3, -1, '고친 전체 글', NULL, 8)")
        io.github.stopthinkingman.kirok.data.db.DbMigrationsV6.STATEMENTS.forEach { migrated.exec(it) }
        // v6 data: a confirmed voice sample, then MIGRATION_6_7.
        migrated.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (1, '가람', 0, 1, 1)")
        migrated.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (2, '나래', 0, 1, 1)")
        migrated.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId) VALUES (3, 'spk1', '가람', 'voice', 1), (3, 'spk2', '다온', 'ai', NULL)")
        migrated.exec("INSERT INTO voice_samples (id, profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES (4, 1, 'm', 1, X'0000803F', 'call', 6000, 9)")
        io.github.stopthinkingman.kirok.data.db.DbMigrationsV7.STATEMENTS.forEach { migrated.exec(it) }
        create(fresh, 7)
    }

    @After
    fun tearDown() { migrated.close(); fresh.close() }

    private fun tables(c: Connection) = c.rows("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE '%_fts_%' ORDER BY name").map { it[0] as String }

    @Test
    fun migratedSchemaEqualsFreshV7() {
        assertEquals(tables(fresh), tables(migrated))
        for (t in tables(fresh)) {
            fun cols(c: Connection) = c.rows("PRAGMA table_info(`$t`)").map { listOf(it[1], it[2], it[3], it[4]?.toString(), it[5]) }.sortedBy { it[0].toString() }
            assertEquals("columns of $t", cols(fresh), cols(migrated))
            fun idx(c: Connection) = c.rows("PRAGMA index_list(`$t`)").filter { !(it[1] as String).startsWith("sqlite_autoindex") }.map { r ->
                listOf(r[1], r[2], c.rows("PRAGMA index_info(`${r[1]}`)").map { it[2] })
            }.sortedBy { it[0].toString() }
            assertEquals("indices of $t", idx(fresh), idx(migrated))
            fun fks(c: Connection) = c.rows("PRAGMA foreign_key_list(`$t`)").map { listOf(it[2], it[3], it[4], it[6]) }
            assertEquals("foreign keys of $t", fks(fresh), fks(migrated))
        }
    }

    @Test
    fun summariesMigratedForLiveSummarizedRecordingsOnly() {
        val rows = migrated.rows("SELECT recordingId, templateKey, type, state, isPrimary, resultJson, plainText, todoCount, attempts, inputRev, requestedProvider FROM summaries ORDER BY recordingId")
        assertEquals(1, rows.size) // #2 is deleted, #3 has no summary
        val r = rows.single()
        assertEquals(1, r[0]); assertEquals("builtin:meeting", r[1]); assertEquals("meeting", r[2]); assertEquals("DONE", r[3])
        assertEquals(1, r[4]); assertEquals("{\"title\":\"주간\"}", r[5]); assertEquals(2, r[7]); assertEquals(0, r[8]); assertEquals(0, r[9])
        // New NOT NULL recordings columns got their defaults; existing data untouched.
        val rec = migrated.rows("SELECT transcriptRev, askExcluded, sourceId, state, summaryJson FROM recordings WHERE id = 1").single()
        assertEquals(listOf<Any?>(0, 0, null, "DONE", "{\"title\":\"주간\"}"), rec)
        assertEquals(3, migrated.rows("SELECT COUNT(*) FROM recordings").single()[0])
        assertEquals(1, migrated.rows("SELECT COUNT(*) FROM highlights").single()[0])
    }

    @Test
    fun v5DataSurvivesMigrationToV6() {
        val edits = migrated.rows("SELECT recordingId, wordStart, text, speaker, updatedAtMs, origin FROM transcript_edits ORDER BY recordingId")
        assertEquals(listOf<Any?>(1, 0, "견적서를 보내 주세요.", "spk1", 7, "user"), edits[0])
        assertEquals(listOf<Any?>(3, -1, "고친 전체 글", null, 8, "user"), edits[1])
        assertEquals(listOf<Any?>(2, "{\"text\":\"견적서를 보내 주세요\"}"), migrated.rows("SELECT transcriptRev, transcriptJson FROM recordings WHERE id = 3").single())
        assertEquals(0, migrated.rows("SELECT COUNT(*) FROM correction_guesses").single()[0])
        assertEquals(0, migrated.rows("SELECT COUNT(*) FROM term_suggestions").single()[0])
        // New rows take the column defaults; deleting a recording removes its guesses (ON DELETE CASCADE).
        migrated.exec("PRAGMA foreign_keys = ON")
        migrated.exec("INSERT INTO correction_guesses (recordingId, wordStart, fromText, toText, source, sourceHash, createdAtMs) VALUES (3, -1, '고친', '고칠', 'glossary', 'h', 1)")
        assertEquals(listOf<Any?>(0, "PENDING"), migrated.rows("SELECT nth, status FROM correction_guesses").single())
        migrated.exec("INSERT INTO term_suggestions (term, misheard, source, createdAtMs, updatedAtMs) VALUES ('김민수', '김민스', 'edit', 1, 1)")
        assertEquals(listOf<Any?>(1, "PENDING"), migrated.rows("SELECT count, status FROM term_suggestions").single())
        migrated.exec("DELETE FROM recordings WHERE id = 3")
        assertEquals(0, migrated.rows("SELECT COUNT(*) FROM correction_guesses").single()[0])
    }

    @Test
    fun samplesStoredBeforeV7StayConfirmedByTheUser() {
        val r = migrated.rows("SELECT id, profileId, modelId, dim, channel, speechMs, createdAtMs, origin, sourceRecordingId, sourceSpeaker, hex(vector) FROM voice_samples").single()
        assertEquals(listOf<Any?>(4, 1, "m", 1, "call", 6000, 9, "user", null, null, "0000803F"), r)
    }

    /** Whether the app or the user gave a name found by voice was not stored before v7, so it counts as the user's. */
    @Test
    fun namesStoredBeforeV7AreNotTheApps() {
        assertEquals(listOf(listOf<Any?>("가람", "voice", 1, 0), listOf<Any?>("다온", "ai", null, 0)),
            migrated.rows("SELECT alias, origin, profileId, byApp FROM speaker_aliases WHERE recordingId = 3 ORDER BY speaker"))
    }

    @Test
    fun everyProfileGetsAnIdentityOfItsOwn() {
        val ids = migrated.rows("SELECT uid FROM voice_profiles").map { it[0] as String }
        assertEquals(2, ids.toSet().size)
        assertTrue(ids.toString(), ids.all { it.matches(Regex("[0-9a-f]{32}")) })
    }

    @Test
    fun aSeparationJobGetsItsDefaultsAndGoesWithTheRecording() {
        migrated.exec("INSERT INTO diarize_jobs (recordingId, state, createdAtMs, updatedAtMs) VALUES (3, 'QUEUED', 1, 1)")
        assertEquals(listOf<Any?>(0, 0, 0, 0, null, null, null), migrated.rows("SELECT attempts, manual, holdSummary, summaryReleased, holdUntilMs, reason, transcriptKey FROM diarize_jobs").single())
        migrated.exec("DELETE FROM recordings WHERE id = 3")
        assertEquals(0, migrated.rows("SELECT COUNT(*) FROM diarize_jobs").single()[0])
    }

    @Test
    fun ftsRebuiltWithSearchExtra() {
        assertEquals(listOf(1), migrated.rows("SELECT rowid FROM recordings_fts WHERE recordings_fts MATCH '\"견적*\"'").map { it[0] })
        migrated.exec("UPDATE recordings SET searchExtra = '화이트보드 납기' WHERE id = 3")
        migrated.exec("INSERT INTO recordings_fts(recordings_fts) VALUES('rebuild')")
        assertEquals(listOf(3), migrated.rows("SELECT rowid FROM recordings_fts WHERE recordings_fts MATCH '\"납기*\"'").map { it[0] })
    }

    @Test
    fun summaryCascadeAndUniqueKey() {
        migrated.exec("INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, attempts, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs) VALUES (3, 'builtin:brief', '', '', 'brief', 'PENDING', 0, 0, 0, 0, 1, 1)")
        val dup = runCatching { migrated.exec("INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, attempts, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs) VALUES (3, 'builtin:brief', '', '', 'brief', 'PENDING', 0, 0, 0, 0, 1, 1)") }
        assertTrue("(recordingId, templateKey) must be unique", dup.isFailure)
        migrated.exec("DELETE FROM recordings WHERE id = 3")
        assertEquals(0, migrated.rows("SELECT COUNT(*) FROM summaries WHERE recordingId = 3").single()[0])
    }

    @Suppress("unused") private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
}

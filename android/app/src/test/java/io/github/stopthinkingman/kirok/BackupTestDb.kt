package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.db.DbGuards
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * A real SQLite database (sqlite-jdbc) created from Room's exported `schemas/…/5.json` (tables, indices, FTS content
 * sync triggers) plus [DbGuards.ON_OPEN], exactly what the app has after Room opens it. [BackupSql] over JDBC so
 * the backup code under test runs the same SQL as on the device.
 */
class BackupTestDb(file: File? = null, guards: Boolean = true) : BackupSql, AutoCloseable {
    val c: Connection = DriverManager.getConnection(if (file == null) "jdbc:sqlite::memory:" else "jdbc:sqlite:${file.path}")

    init {
        exec("PRAGMA foreign_keys = ON")
        if (file == null || query("SELECT name FROM sqlite_master WHERE name = 'recordings'").isEmpty()) create(this, 5)
        if (guards) DbGuards.ON_OPEN.forEach { exec(it) }
    }

    override fun query(sql: String, args: List<Any?>): List<SqlRow> = c.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> if (a is ByteArray) st.setBytes(i + 1, a) else st.setObject(i + 1, a) }
        st.executeQuery().use { rs ->
            val md = rs.metaData
            buildList {
                while (rs.next()) {
                    val row = LinkedHashMap<String, Any?>()
                    for (i in 1..md.columnCount) {
                        row[md.getColumnLabel(i)] = when (val v = rs.getObject(i)) {
                            is Int -> v.toLong()
                            is Float -> v.toDouble()
                            else -> v
                        }
                    }
                    add(row)
                }
            }
        }
    }

    override fun exec(sql: String, args: List<Any?>) {
        c.prepareStatement(sql).use { st -> args.forEachIndexed { i, a -> if (a is ByteArray) st.setBytes(i + 1, a) else st.setObject(i + 1, a) }; st.execute() }
    }

    fun exec(sql: String) = exec(sql, emptyList())

    override fun insert(table: String, values: SqlRow): Long {
        val cols = values.keys.toList()
        val sql = "INSERT INTO `$table` (${cols.joinToString(",") { "`$it`" }}) VALUES (${cols.joinToString(",") { "?" }})"
        val changed = c.prepareStatement(sql).use { st -> cols.forEachIndexed { i, k -> val v = values[k]; if (v is ByteArray) st.setBytes(i + 1, v) else st.setObject(i + 1, v) }; st.executeUpdate() }
        if (changed == 0) return -1
        return (query("SELECT last_insert_rowid() AS id").single()["id"] as Number).toLong()
    }

    override fun <T> tx(block: () -> T): T {
        if (!c.autoCommit) return block()
        c.autoCommit = false
        try {
            val r = block()
            c.commit()
            return r
        } catch (e: Throwable) {
            c.rollback()
            throw e
        } finally {
            c.autoCommit = true
        }
    }

    fun count(sql: String, vararg args: Any?): Long = (query(sql, args.toList()).single().values.single() as Number).toLong()

    override fun close() = c.close()

    companion object {
        val schemaDir = File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase")

        fun schema(v: Int): JsonObject = Json.parseToJsonElement(File(schemaDir, "$v.json").readText()).jsonObject["database"]!!.jsonObject

        fun create(db: BackupTestDb, v: Int) {
            for (e in schema(v)["entities"]!!.jsonArray.map { it.jsonObject }) {
                val t = e["tableName"]!!.jsonPrimitive.content
                db.exec(e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", t))
                e["indices"]?.jsonArray?.forEach { db.exec(it.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", t)) }
                e["contentSyncTriggers"]?.jsonArray?.forEach { db.exec(it.jsonPrimitive.content) }
            }
        }

        /** Every table → its columns, from the Room schema. */
        fun columns(v: Int = 5): Map<String, List<String>> = schema(v)["entities"]!!.jsonArray.map { it.jsonObject }
            .associate { e -> e["tableName"]!!.jsonPrimitive.content to e["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content } }
    }
}

/** Synthetic sample data (no real recordings, no real secrets). */
object BackupSamples {
    fun sha(n: Int) = "%064x".format(n)

    fun recording(
        db: BackupTestDb, id: Long, sha: String? = sha(id.toInt()), state: String = "DONE", transcript: String? = "전사 $id 견적서",
        deleted: Long? = null, uri: String = "content://media/external/audio/media/$id", note: String? = null,
        reason: String? = null, interaction: String? = null, collectionId: Long? = null, sourceId: Long? = null,
        name: String = "Voice $id.m4a", path: String = "Recordings/Voice Recorder/", volume: String? = "external_primary",
    ) = db.exec(
        "INSERT INTO recordings (id, mediaUri, displayName, relativePath, mimeType, source, sizeBytes, durationMs, dateAddedSec, audioSha256, " +
            "state, stateReason, autoEligible, summaryTemplate, todoCount, diarized, attempts, costMicros, createdAtMs, updatedAtMs, deletedAtMs, " +
            "starred, titleEdited, transcriptText, transcriptJson, summaryText, userNote, interactionId, remoteFileName, bridgeJobId, transcriptRev, askExcluded, " +
            "collectionId, sourceId, volume, title) VALUES (?, ?, ?, ?, 'audio/mp4', 'VOICE', ?, 60000, 1700000000, ?, ?, ?, 1, 'AUTO', 0, 0, 2, 3200, 1, 2, ?, 0, 0, ?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?, ?, ?)",
        listOf(
            id, uri, name, path, 1000 + id, sha, state, reason, deleted, transcript, transcript?.let { "{\"u\":[]}" },
            transcript?.let { "요약 $id 납기" }, note, interaction, interaction?.let { "files/x$id" }, interaction?.let { "job$id" },
            collectionId, sourceId, volume, if (deleted != null && reason == "삭제됨") null else "제목 $id",
        ),
    )

    fun children(db: BackupTestDb, rid: Long) {
        db.exec("INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, bridgeJobId, idempotencyKey, attempts, resultJson, plainText, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs) VALUES (?, 'builtin:meeting', '회의', '', 'meeting', 'DONE', 'j', 'k', 3, '{\"t\":1}', '요약', 1, 0, 1, 1, 1)", listOf(rid))
        db.exec("INSERT INTO highlights (recordingId, startMs, endMs, text, createdAtMs) VALUES (?, 0, 10, '하이라이트', 1)", listOf(rid))
        db.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin) VALUES (?, 'spk0', '나', 'user')", listOf(rid))
        db.exec("INSERT INTO ask_messages (recordingId, role, text, createdAtMs) VALUES (?, 'user', '질문', 1)", listOf(rid))
        db.exec("INSERT INTO transcript_edits (recordingId, wordStart, text, updatedAtMs) VALUES (?, 0, '고침', 1)", listOf(rid))
        db.exec("INSERT INTO polished_utterances (recordingId, wordStart, text, sourceHash, createdAtMs) VALUES (?, 0, '정리', 'h', 1)", listOf(rid))
        db.exec("INSERT INTO moments (recordingId, tMs, text, origin, createdAtMs) VALUES (?, 5, '메모 화이트보드', 'PLAYBACK', 1)", listOf(rid))
    }
}

package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.DbMigrations
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards MIGRATION_1_2 against drift from the schema Room exports (schemas/…/2.json). Full structural equality
 * (v1 + migration == fresh v2, via sqlite PRAGMAs) was verified when writing it; this keeps the copied SQL honest.
 */
class MigrationSqlTest {
    private fun schema(v: Int) = Json.parseToJsonElement(
        File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase/$v.json").readText(),
    ).jsonObject["database"]!!.jsonObject

    private fun entity(v: Int, table: String) = schema(v)["entities"]!!.jsonArray.map { it.jsonObject }
        .first { it["tableName"]!!.jsonPrimitive.content == table }

    private fun sql(e: kotlinx.serialization.json.JsonObject, table: String) =
        e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table)

    @Test
    fun schemaVersionsExported() {
        assertEquals(5, schema(5)["version"]!!.jsonPrimitive.content.toInt())
        assertEquals(4, schema(4)["version"]!!.jsonPrimitive.content.toInt())
        assertTrue(sql(entity(4, "speaker_aliases"), "speaker_aliases").contains("`origin` TEXT NOT NULL DEFAULT 'user'"))
        assertEquals(2, schema(2)["version"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun ftsStatementMatchesExportedSchema() {
        assertEquals(sql(entity(2, "recordings_fts"), "recordings_fts"), DbMigrations.FTS_V2_CREATE)
        assertTrue(DbMigrations.FTS_V2_CREATE in DbMigrations.V1_TO_V2)
    }

    @Test
    fun newTablesAndIndicesMatchExportedSchema() {
        for (t in listOf("ask_messages", "highlights")) {
            val e = entity(2, t)
            assertTrue("$t table", sql(e, t) in DbMigrations.V1_TO_V2)
            e["indices"]!!.jsonArray.forEach { idx ->
                assertTrue("$t index", idx.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", t) in DbMigrations.V1_TO_V2)
            }
        }
        val recIdx = entity(2, "recordings")["indices"]!!.jsonArray.map { it.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", "recordings") }
        assertTrue(recIdx.any { it in DbMigrations.V1_TO_V2 && "deletedAtMs" in it })
    }

    @Test
    fun everyNewRecordingsColumnIsAdded() {
        fun cols(v: Int) = entity(v, "recordings")["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }.toSet()
        val added = cols(2) - cols(1)
        assertEquals(setOf("deletedAtMs", "starred", "starredAtMs", "userNote", "titleEdited", "includeMindmap", "tags"), added)
        added.forEach { c -> assertTrue(c, DbMigrations.V1_TO_V2.any { it.startsWith("ALTER TABLE `recordings` ADD COLUMN `$c`") }) }
        // NOT NULL columns need SQL defaults matching @ColumnInfo(defaultValue = "0")
        val v2Fields = entity(2, "recordings")["fields"]!!.jsonArray.map { it.jsonObject }
        listOf("starred", "titleEdited").forEach { c ->
            val f = v2Fields.first { it["columnName"]!!.jsonPrimitive.content == c }
            assertEquals("0", f["defaultValue"]!!.jsonPrimitive.content)
            assertTrue(DbMigrations.V1_TO_V2.any { it.contains("`$c` INTEGER NOT NULL DEFAULT 0") })
        }
    }
}

/** MIGRATION_2_3 statements against `schemas/…/3.json` (every new table, index, column and the FTS table). */
class MigrationSqlV3Test {
    private fun schema(v: Int) = Json.parseToJsonElement(
        File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase/$v.json").readText(),
    ).jsonObject["database"]!!.jsonObject

    private fun entities(v: Int) = schema(v)["entities"]!!.jsonArray.map { it.jsonObject }
        .associateBy { it["tableName"]!!.jsonPrimitive.content }

    private fun sql(raw: String, table: String) = raw.replace("\${TABLE_NAME}", table)

    @Test
    fun everyNewTableAndIndexIsCreated() {
        val v2 = entities(2)
        val v3 = entities(3)
        val created = v3.keys - v2.keys
        assertEquals(13, created.size)
        for (t in created) {
            val e = v3.getValue(t)
            assertTrue("$t table", sql(e["createSql"]!!.jsonPrimitive.content, t) in DbMigrations.V2_TO_V3)
            e["indices"]?.jsonArray?.forEach { idx ->
                assertTrue("$t index", sql(idx.jsonObject["createSql"]!!.jsonPrimitive.content, t) in DbMigrations.V2_TO_V3)
            }
        }
    }

    @Test
    fun recordingsColumnsIndicesAndFts() {
        val v2 = entities(2).getValue("recordings")
        val v3 = entities(3).getValue("recordings")
        fun cols(e: kotlinx.serialization.json.JsonObject) = e["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }.toSet()
        val added = cols(v3) - cols(v2)
        assertEquals(setOf("sourceId", "contentTimeMs", "volume", "transcriptRev", "collectionId", "askExcluded", "searchExtra"), added)
        added.forEach { c -> assertTrue(c, DbMigrations.V2_TO_V3.any { it.startsWith("ALTER TABLE `recordings` ADD COLUMN `$c`") }) }
        val newIdx = v3["indices"]!!.jsonArray.map { sql(it.jsonObject["createSql"]!!.jsonPrimitive.content, "recordings") } -
            v2["indices"]!!.jsonArray.map { sql(it.jsonObject["createSql"]!!.jsonPrimitive.content, "recordings") }.toSet()
        assertEquals(3, newIdx.size)
        newIdx.forEach { assertTrue(it, it in DbMigrations.V2_TO_V3) }
        assertEquals(sql(entities(3).getValue("recordings_fts")["createSql"]!!.jsonPrimitive.content, "recordings_fts"), io.github.stopthinkingman.kirok.data.db.DbMigrationsV3.FTS_V3_CREATE)
        assertEquals(3, schema(3)["version"]!!.jsonPrimitive.content.toInt())
    }
}


/** MIGRATION_4_5 statements against `schemas/…/5.json` (voice profiles/samples, speaker_voice, speaker_aliases.profileId). */
class MigrationSqlV5Test {
    private fun schema(v: Int) = Json.parseToJsonElement(
        File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase/$v.json").readText(),
    ).jsonObject["database"]!!.jsonObject

    private fun entities(v: Int) = schema(v)["entities"]!!.jsonArray.map { it.jsonObject }
        .associateBy { it["tableName"]!!.jsonPrimitive.content }

    private fun sql(raw: String, table: String) = raw.replace("\${TABLE_NAME}", table)

    @Test
    fun newTablesIndicesAndColumnMatchExportedSchema() {
        val v4 = entities(4)
        val v5 = entities(5)
        val created = v5.keys - v4.keys
        assertEquals(setOf("voice_profiles", "voice_samples", "speaker_voice"), created)
        for (t in created) {
            val e = v5.getValue(t)
            assertTrue("$t table", sql(e["createSql"]!!.jsonPrimitive.content, t) in io.github.stopthinkingman.kirok.data.db.DbMigrationsV5.STATEMENTS)
            e["indices"]?.jsonArray?.forEach { idx ->
                assertTrue("$t index", sql(idx.jsonObject["createSql"]!!.jsonPrimitive.content, t) in io.github.stopthinkingman.kirok.data.db.DbMigrationsV5.STATEMENTS)
            }
        }
        val v4Cols = v4.getValue("speaker_aliases")["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }.toSet()
        val v5Cols = v5.getValue("speaker_aliases")["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }.toSet()
        assertEquals(setOf("profileId"), v5Cols - v4Cols)
        assertTrue(io.github.stopthinkingman.kirok.data.db.DbMigrationsV5.STATEMENTS.any { it.startsWith("ALTER TABLE `speaker_aliases` ADD COLUMN `profileId`") })
        assertEquals(5, schema(5)["version"]!!.jsonPrimitive.content.toInt())
    }
}


/** MIGRATION_5_6 statements against `schemas/…/6.json` (correction_guesses, term_suggestions, transcript_edits.origin). */
class MigrationSqlV6Test {
    private fun schema(v: Int) = Json.parseToJsonElement(
        File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase/$v.json").readText(),
    ).jsonObject["database"]!!.jsonObject

    private fun entities(v: Int) = schema(v)["entities"]!!.jsonArray.map { it.jsonObject }
        .associateBy { it["tableName"]!!.jsonPrimitive.content }

    private fun sql(raw: String, table: String) = raw.replace("\${TABLE_NAME}", table)

    @Test
    fun newTablesIndicesAndColumnMatchExportedSchema() {
        val v5 = entities(5)
        val v6 = entities(6)
        val statements = io.github.stopthinkingman.kirok.data.db.DbMigrationsV6.STATEMENTS
        val created = v6.keys - v5.keys
        assertEquals(setOf("correction_guesses", "term_suggestions"), created)
        assertEquals(emptySet<String>(), v5.keys - v6.keys)
        for (t in created) {
            val e = v6.getValue(t)
            assertTrue("$t table", sql(e["createSql"]!!.jsonPrimitive.content, t) in statements)
            e["indices"]?.jsonArray?.forEach { idx ->
                assertTrue("$t index", sql(idx.jsonObject["createSql"]!!.jsonPrimitive.content, t) in statements)
            }
        }
        // Every other table is unchanged except transcript_edits.origin.
        for (t in v5.keys) {
            if (t == "transcript_edits") continue
            assertEquals("$t unchanged", v5.getValue(t)["createSql"], v6.getValue(t)["createSql"])
        }
        fun cols(e: kotlinx.serialization.json.JsonObject) = e["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }
        assertEquals(listOf("origin"), cols(v6.getValue("transcript_edits")) - cols(v5.getValue("transcript_edits")).toSet())
        val origin = v6.getValue("transcript_edits")["fields"]!!.jsonArray.map { it.jsonObject }.first { it["columnName"]!!.jsonPrimitive.content == "origin" }
        assertEquals("'user'", origin["defaultValue"]!!.jsonPrimitive.content)
        assertTrue(origin["notNull"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(sql(v6.getValue("transcript_edits")["createSql"]!!.jsonPrimitive.content, "transcript_edits").contains("`origin` TEXT NOT NULL DEFAULT 'user'"))
        assertEquals("ALTER TABLE `transcript_edits` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'user'", io.github.stopthinkingman.kirok.data.db.DbMigrationsV6.ADD_ORIGIN)
        assertTrue(io.github.stopthinkingman.kirok.data.db.DbMigrationsV6.ADD_ORIGIN in statements)
        assertEquals(6, statements.size)
        assertEquals(6, schema(6)["version"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun noDestructiveFallbackInAppSources() {
        val hits = File("src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("fallbackToDestructive") }.toList()
        assertEquals(emptyList<File>(), hits)
    }
}

/** MIGRATION_6_7 statements against `schemas/…/7.json` (voice_samples origin/source, diarize_jobs). */
class MigrationSqlV7Test {
    private fun entities(v: Int) = BackupTestDb.schema(v)["entities"]!!.jsonArray.map { it.jsonObject }
        .associateBy { it["tableName"]!!.jsonPrimitive.content }

    @Test
    fun oneTableAndFiveColumnsAreAdded() {
        val v6 = entities(6)
        val v7 = entities(7)
        val statements = io.github.stopthinkingman.kirok.data.db.DbMigrationsV7.STATEMENTS
        assertEquals(setOf("diarize_jobs"), v7.keys - v6.keys)
        assertEquals(emptySet<String>(), v6.keys - v7.keys)
        for (t in v6.keys - "voice_samples" - "speaker_aliases" - "voice_profiles") assertEquals("$t unchanged", v6.getValue(t)["createSql"], v7.getValue(t)["createSql"])
        assertTrue(v7.getValue("diarize_jobs")["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", "diarize_jobs") in statements)
        fun added(t: String) = BackupTestDb.columns(7).getValue(t) - BackupTestDb.columns(6).getValue(t).toSet()
        assertEquals(listOf("origin", "sourceRecordingId", "sourceSpeaker"), added("voice_samples"))
        assertEquals(listOf("byApp"), added("speaker_aliases")); assertEquals(listOf("uid"), added("voice_profiles"))
        assertEquals(7, statements.size)
    }
}

package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.TombstoneTables
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** §7.4: a new child table that is not added to the purge list would keep a deleted recording's content. */
class TombstoneTablesTest {
    private val tables = Json.parseToJsonElement(File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase/7.json").readText())
        .jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray.map { it.jsonObject }
        .associate { e -> e["tableName"]!!.jsonPrimitive.content to e["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content } }

    @Test
    fun everyTableWithRecordingIdIsPurgedOrKeptOnPurpose() {
        val withRecordingId = tables.filterValues { "recordingId" in it }.keys
        val covered = TombstoneTables.PURGED.toSet() + TombstoneTables.KEPT.keys
        assertEquals("uncovered: ${withRecordingId - covered}", emptySet<String>(), withRecordingId - covered)
        TombstoneTables.PURGED.forEach { assertTrue("$it must exist with recordingId", "recordingId" in tables[it].orEmpty()) }
        assertTrue(TombstoneTables.PURGED.containsAll(listOf("summaries", "moments", "transcript_edits", "polished_utterances", "speaker_voice", "correction_guesses", "diarize_jobs")))
        assertFalse("billing rows must never be purged", "cost_ledger" in TombstoneTables.PURGED)
    }

    @Test
    fun purgeClearsV3Content() {
        val r = RecordingEntity(
            id = 1, mediaUri = "u", displayName = "a", source = RecordingSource.VOICE, sizeBytes = 1, durationMs = 1,
            dateAddedSec = 1, state = RecordingState.DONE, searchExtra = "사진 글자", collectionId = 3, transcriptRev = 4,
            askExcluded = true, sourceId = 9, audioSha256 = "sha",
        )
        val p = RecordingDeleter.purged(r, 10)
        assertNull(p.searchExtra); assertNull(p.collectionId); assertEquals(0, p.transcriptRev); assertFalse(p.askExcluded)
        assertEquals("sha", p.audioSha256) // de-duplication keys stay
        assertEquals(9L, p.sourceId)
    }
}

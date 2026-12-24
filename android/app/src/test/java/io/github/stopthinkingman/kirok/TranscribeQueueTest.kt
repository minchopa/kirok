package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.prefs.*
import io.github.stopthinkingman.kirok.network.stt.*
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscribeQueueTest {
    /** Another engine is chosen while only the speakers are being matched: nothing is left to send, and what is paid for is kept. */
    @Test fun aTranscribedOneIsNotHeldForAnotherEngine() {
        val matching = rec(1, RecordingState.UPLOADING).copy(stateReason = MaiSplit.MATCHING)
        assertEquals(matching, TranscribeQueue.holdForEngineChange(matching, now))
        assertEquals(RecordingState.NEEDS_ACTION, TranscribeQueue.holdForEngineChange(matching.copy(stateReason = null), now).state)
        assertEquals("화자 맞추는 중", io.github.stopthinkingman.kirok.ui.common.Format.stateLabel(RecordingState.UPLOADING, MaiSplit.MATCHING))
        assertEquals("업로드 중", io.github.stopthinkingman.kirok.ui.common.Format.stateLabel(RecordingState.UPLOADING, MaiSplit.PREPARING))
        assertTrue(MaiSplit.MATCHING.startsWith("전사는 끝났고"))
    }

    @Test fun approvedLocalQueueCannotReachGemini() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("settings").toFile()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("test.preferences_pb") }
            var rows = emptyList<RecordingEntity>()
            val settings = SettingsRepository(store, KeystoreSecretCipher()) {
                rows = rows.map { TranscribeQueue.holdForEngineChange(it, now) }
            }
            settings.selectEngine(SttEngineId.LOCAL_COHERE)
            rows = listOf(rec(1, RecordingState.QUEUED), rec(2, RecordingState.RETRYING))
            settings.selectEngine(SttEngineId.LOCAL_COHERE)
            assertTrue(rows.all(TranscribeQueue::isRunnable))
            settings.selectEngine(SttEngineId.GEMINI)
            assertEquals(SttEngineId.GEMINI, settings.current().sttEngine)
            MockWebServer().use { server ->
                server.enqueue(okhttp3.mockwebserver.MockResponse())
                if (TranscribeQueue.next(rows, emptySet(), now) != null) {
                    val client = io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient(
                        okhttp3.OkHttpClient(), { "test" }, server.url("/").toString()
                    )
                    runCatching { client.uploadFile(sampleAudio) }
                }
                assertEquals(0, server.requestCount)
            }
            assertTrue(rows.all { it.state == RecordingState.NEEDS_ACTION && !it.autoEligible })
            val resume = rec(3, RecordingState.RETRYING, interaction = "br:1")
            val summary = rec(4, RecordingState.RETRYING, transcript = "text")
            rows = listOf(rec(1, RecordingState.QUEUED), resume, summary)
            settings.setMaiProvider(MaiProvider.AZURE)
            assertEquals(RecordingState.NEEDS_ACTION, rows.first().state)
            assertEquals(listOf(resume, summary), rows.drop(1))
            for (target in listOf(SttEngineId.AUTO, SttEngineId.MAI_2_5)) {
                rows = listOf(rec(1, RecordingState.QUEUED), rec(2, RecordingState.RETRYING), resume)
                settings.selectEngine(target)
                assertTrue(rows.take(2).all { it.state == RecordingState.NEEDS_ACTION && !it.autoEligible })
                assertEquals(resume, rows.last())
                if (target == SttEngineId.AUTO) {
                    assertTrue(settings.current().consentedEngines.containsAll(setOf("auto", "gemini", "mai")))
                    settings.setSttPreferCost(true)
                    assertTrue(settings.current().sttPreferCost)
                }
            }
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            dir.deleteRecursively()
        }
    }
    private val now = 1_765_000_000_000L

    private fun rec(
        id: Long, state: RecordingState, transcript: String? = null, interaction: String? = null, remote: String? = null,
        attempts: Int = 0, updatedAtMs: Long = now - 24 * 3600_000L,
    ) = RecordingEntity(
        id = id, mediaUri = "u$id", displayName = "d$id", source = RecordingSource.VOICE, sizeBytes = 1,
        durationMs = 60_000, dateAddedSec = 1, state = state, transcriptText = transcript,
        interactionId = interaction, remoteFileName = remote, attempts = attempts, updatedAtMs = updatedAtMs,
    )

    @Test
    fun singleUniqueQueueName() {
        assertEquals("kirok_queue", TranscribeQueue.UNIQUE_NAME)
    }

    @Test
    fun drainsOneAtATimeEachOncePerPass() {
        val rows = listOf(
            rec(3, RecordingState.QUEUED),
            rec(1, RecordingState.RETRYING),
            rec(2, RecordingState.DETECTED), // held / not queued: never auto-processed
            rec(4, RecordingState.SKIPPED),
            rec(5, RecordingState.RETRYING, transcript = "t"), // summary retry, not ours
            rec(6, RecordingState.TRANSCRIBING, interaction = "int-6"), // resume first (already billed)
        )
        val attempted = mutableSetOf<Long>()
        val order = generateSequence { TranscribeQueue.next(rows, attempted, now)?.also { attempted += it.id } }.map { it.id }.toList()
        assertEquals(listOf(6L, 1L, 3L), order)
        assertNull(TranscribeQueue.next(rows, attempted, now))
    }

    @Test
    fun retryLimitUsesPerRecordingAttempts() {
        val e = GeminiException.Network(java.io.IOException("x"))
        assertTrue(TranscribeQueue.shouldRetry(e, 0))
        assertTrue(TranscribeQueue.shouldRetry(e, TranscribeQueue.MAX_ATTEMPTS - 2))
        assertFalse(TranscribeQueue.shouldRetry(e, TranscribeQueue.MAX_ATTEMPTS - 1))
        assertFalse(TranscribeQueue.shouldRetry(GeminiException.InteractionFailed("x"), 0))
        assertFalse(TranscribeQueue.shouldRetry(GeminiException.PollTimeout("x"), 0))
    }

    @Test
    fun backoffDoublesAndCaps() {
        assertEquals(60_000L, TranscribeQueue.backoffMs(1))
        assertEquals(120_000L, TranscribeQueue.backoffMs(2))
        assertEquals(TranscribeQueue.MAX_BACKOFF_MS, TranscribeQueue.backoffMs(50))
    }

    @Test
    fun orphanedRemoteFilesAreOnlyNonRunnableOnes() {
        val rows = listOf(
            rec(1, RecordingState.NEEDS_ACTION, interaction = "int-1", remote = "files/a"), // retries exhausted / timeout
            rec(2, RecordingState.TRANSCRIBING, interaction = "int-2", remote = "files/b"), // resumable: keep
            rec(3, RecordingState.QUEUED, remote = "files/c"), // handled by its own stale cleanup
            rec(4, RecordingState.DONE, remote = "files/d"),
            rec(5, RecordingState.NEEDS_ACTION),
        )
        assertEquals(listOf(1L, 4L), TranscribeQueue.orphanedRemoteFiles(rows).map { it.id })
    }

    @Test
    fun retryingRowsWaitOutTheirBackoff() {
        // just failed (attempt 2 → 2 min backoff): an appended follow-up pass must not retry it immediately
        val fresh = rec(1, RecordingState.RETRYING, attempts = 2, updatedAtMs = now - 30_000)
        val queued = rec(2, RecordingState.QUEUED)
        assertEquals(2L, TranscribeQueue.next(listOf(fresh, queued), emptySet(), now)!!.id)
        assertNull(TranscribeQueue.next(listOf(fresh), emptySet(), now))
        assertEquals(90_000L, TranscribeQueue.nextRetryDelayMs(listOf(fresh, queued), now))
        // once due it is picked again
        assertEquals(1L, TranscribeQueue.next(listOf(fresh), emptySet(), now + 90_000)!!.id)
        assertNull(TranscribeQueue.nextRetryDelayMs(listOf(queued), now))
    }

    @Test
    fun remoteNameKeptUntilDeletionConfirmed() {
        assertTrue(TranscribeQueue.keepRemoteNameAfterDeleteFailure(GeminiException.Network(java.io.IOException("x"))))
        assertTrue(TranscribeQueue.keepRemoteNameAfterDeleteFailure(GeminiException.Http(503, "")))
        assertTrue(TranscribeQueue.keepRemoteNameAfterDeleteFailure(GeminiException.Http(400, "expired")))
        assertTrue(TranscribeQueue.keepRemoteNameAfterDeleteFailure(GeminiException.Http(429, "")))
        assertTrue(TranscribeQueue.keepRemoteNameAfterDeleteFailure(GeminiException.Auth("no key"))) // no answer at all
        assertTrue(TranscribeQueue.keepRemoteNameAfterDeleteFailure(GeminiException.Auth("HTTP 401", 401)))
        assertFalse(TranscribeQueue.keepRemoteNameAfterDeleteFailure(GeminiException.Auth("HTTP 403", 403)))
        assertTrue(TranscribeQueue.keepRemoteNameAfterDeleteFailure(IllegalStateException()))
        assertFalse(TranscribeQueue.keepRemoteNameAfterDeleteFailure(GeminiException.Http(404, "")))
    }
}

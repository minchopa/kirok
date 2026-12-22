package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.BudgetDecision
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingStateMachine
import io.github.stopthinkingman.kirok.data.repo.TombstoneStore
import io.github.stopthinkingman.kirok.data.repo.claimUpload
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * The stored interaction and its file are gone (48 h, or a key of another project) and the user presses "다시 시도":
 * what Gemini answers to the DELETE of the old file decides whether the recording may be uploaded again.
 */
class GeminiFileGoneTest {
    private val now = 1_765_000_000_000L
    private val server = MockWebServer()
    private val bytes = ByteArray(1000) { it.toByte() }
    private val audio = AudioSource("audio.m4a", "audio/mp4", bytes.size.toLong(), open = { ByteArrayInputStream(bytes) })
    private val estimate = BudgetGuard().estimateMicros(60_000)

    /** Answer to DELETE of the old file; [LOST] drops the connection. */
    @Volatile private var deleteAnswer = 200
    @Volatile private var uploads = 0
    @Volatile private var interactions = 0
    @Volatile private var newFileDeleted = 0

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val json = MockResponse().setBody("{}")
                return when {
                    path == "/v1beta/interactions/old" -> json.setResponseCode(404)
                    path == "/v1beta/files/old" -> when {
                        request.method != "DELETE" -> json.setResponseCode(403)
                        deleteAnswer == LOST -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        else -> json.setResponseCode(deleteAnswer)
                    }
                    path == "/upload/v1beta/files" -> json.setHeader("X-Goog-Upload-URL", server.url("/session").toString())
                    path == "/session" -> MockResponse().setBody("""{"file":${file("files/new${++uploads}")}}""")
                    path.startsWith("/v1beta/files/new") ->
                        if (request.method == "DELETE") json.also { newFileDeleted++ } else MockResponse().setBody(file(path.removePrefix("/v1beta/")))
                    path == "/v1beta/interactions" -> MockResponse().setBody("""{"id":"new-${++interactions}","status":"in_progress"}""")
                    path.startsWith("/v1beta/interactions/new-") ->
                        MockResponse().setBody("""{"status":"completed","outputs":[{"type":"text","text":"안녕하세요"}]}""")
                    else -> json.setResponseCode(400)
                }
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun file(name: String) = """{"name":"$name","uri":"https://example.invalid/$name","state":"ACTIVE"}"""

    private fun client() = GeminiTranscribeClient(
        OkHttpClient(), { "test-key" }, server.url("/").toString(), pollIntervalMs = 1, maxPollIntervalMs = 2, fileActivePollMs = 1,
    )

    /** The row and ledger steps of TranscribeWorker around the real client; the row was submitted and billed days ago. */
    private inner class Queue {
        var row = RecordingEntity(
            id = 1, mediaUri = "content://media/external/audio/media/1", displayName = "a.m4a", source = RecordingSource.VOICE,
            sizeBytes = bytes.size.toLong(), durationMs = 60_000, dateAddedSec = 1, state = RecordingState.TRANSCRIBING,
            interactionId = "old", remoteFileName = "files/old", costMicros = estimate,
        )
        val costs = BudgetLedgerTest.FakeStore()
        val ledger = BudgetLedger(costs)
        var nameWhenSubmitted: String? = null
        val store = object : TombstoneStore {
            override suspend fun <T> tx(block: suspend () -> T): T = block()
            override suspend fun getRaw(id: Long) = row
            override suspend fun put(e: RecordingEntity) { row = e }
            override suspend fun hasActiveUri(uri: String) = false
            override suspend fun tombstones() = emptyList<RecordingEntity>()
            override suspend fun deleteChildren(recordingId: Long) = Unit
            override suspend fun releaseBudget(recordingId: Long) = ledger.release(recordingId)
        }
        val listener = object : TranscribeListener {
            override suspend fun onFileUploaded(remoteFileName: String) { row = row.copy(remoteFileName = remoteFileName) }
            override suspend fun onSubmitting() { row = row.copy(state = RecordingState.TRANSCRIBING) }
            override suspend fun onInteractionCreated(interactionId: String) {
                nameWhenSubmitted = row.remoteFileName
                row = row.copy(interactionId = interactionId, costMicros = estimate)
                ledger.confirm(1, interactionId, 60_000, estimate, now)
            }
            override suspend fun onRemoteFileDeleted(remoteFileName: String) {
                if (row.remoteFileName == remoteFileName) row = row.copy(remoteFileName = null)
            }
        }

        /** TranscribeWorker.deleteRemote */
        suspend fun deleteRemote(name: String): Boolean = TranscribeQueue.remoteNameSettled { client().deleteFile(name) }
            .also { if (it && row.remoteFileName == name) row = row.copy(remoteFileName = null) }

        /** Resume finds no interaction: NEEDS_ACTION. */
        suspend fun expire() {
            ledger.confirm(1, "old", 60_000, estimate, now)
            try { client().resume("old", row.remoteFileName, listener); fail() } catch (e: GeminiException) { assertTrue(e.interactionGone) }
            row = row.copy(state = RecordingState.NEEDS_ACTION, interactionId = null)
            ledger.release(1)
            row.remoteFileName?.let { deleteRemote(it) }
        }

        fun pressRetry() {
            assertEquals(RecordingState.QUEUED, RecordingStateMachine.retryTarget(false, row.interactionId != null))
            row = row.copy(state = RecordingState.QUEUED, attempts = 0)
        }

        /** false: the old file could not be cleaned up, tried again later. */
        suspend fun run(): Boolean {
            val rec = checkNotNull(TranscribeQueue.next(listOf(row), emptySet(), now))
            // Room for the old charge and exactly one more.
            assertTrue(store.claimUpload(1, ledger, estimate * 2, now) is BudgetDecision.Allowed)
            assertNull(TranscribeQueue.heldUpload(rec))
            rec.remoteFileName?.let {
                if (!deleteRemote(it)) {
                    row = row.copy(state = RecordingState.RETRYING, attempts = row.attempts + 1, updatedAtMs = 0)
                    return false
                }
            }
            val t = client().transcribe(audio, TranscriptionOptions(durationMs = 60_000), listener)
            row = row.copy(state = RecordingState.TRANSCRIBED, transcriptText = t.text, interactionId = null)
            return true
        }

        fun assertDoneOnce(where: String) {
            assertEquals(where, RecordingState.TRANSCRIBED, row.state)
            assertEquals("$where: uploaded once", 1, uploads)
            assertEquals("$where: submitted once", 1, interactions)
            assertEquals("$where: the new name replaced the old one", "files/new1", nameWhenSubmitted)
            assertNull("$where: deleted after completion", row.remoteFileName)
            assertEquals(where, 1, newFileDeleted)
            assertEquals("$where: old and new, once each", listOf("old" to estimate, "new-1" to estimate), costs.rows.map { it.interactionId to it.costMicros })
        }
    }

    private fun reset() { uploads = 0; interactions = 0; newFileDeleted = 0 }

    @Test fun unreachableFileIsUploadedAgainOnRetry() = runBlocking {
        // The first cleanup fails otherwise, so that the name is still there at the retry, or gets the same answer.
        for (code in listOf(403, 404)) for (atFirst in listOf(500, LOST, code)) {
            val where = "$atFirst, then $code"
            reset()
            val q = Queue()
            deleteAnswer = atFirst
            q.expire()
            assertEquals(where, "files/old".takeIf { atFirst != code }, q.row.remoteFileName)
            deleteAnswer = code
            q.pressRetry()
            assertTrue(where, q.run())
            q.assertDoneOnce(where)
        }
    }

    @Test fun otherFailuresKeepTheNameAndUploadNothing() = runBlocking {
        for (code in listOf(401, 429, 500, LOST)) {
            reset()
            val q = Queue()
            deleteAnswer = code
            q.expire()
            q.pressRetry()
            assertEquals("$code", false, q.run())
            assertEquals("$code", "files/old", q.row.remoteFileName)
            assertEquals("$code", 0, uploads)
            assertEquals("$code", 0, interactions)
            // One reservation waits for the next try, which uses it.
            assertEquals("$code", listOf("old", null), q.costs.rows.map { it.interactionId })
            deleteAnswer = 200
            assertTrue("$code", q.run())
            q.assertDoneOnce("$code")
        }
    }

    /** The sweep of finished, held and deleted recordings asks again only while the answer says nothing about the file. */
    @Test fun sweepStopsAskingForAnUnreachableFile() = runBlocking {
        for (deletedAt in listOf(null, now)) for ((code, left) in listOf(403 to 0, 404 to 0, 200 to 0, 401 to 1, 429 to 1, 500 to 1, LOST to 1)) {
            val q = Queue()
            q.row = q.row.copy(state = RecordingState.SKIPPED, interactionId = null, deletedAtMs = deletedAt)
            deleteAnswer = code
            TranscribeQueue.orphanedRemoteFiles(listOf(q.row)).forEach { q.deleteRemote(it.remoteFileName!!) }
            assertEquals("$code", left, TranscribeQueue.orphanedRemoteFiles(listOf(q.row)).size)
        }
    }

    private companion object { const val LOST = -1 }
}

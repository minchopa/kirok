package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.BudgetDecision
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.data.budget.NetworkPolicy
import io.github.stopthinkingman.kirok.data.budget.NetworkRoute
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.repo.TombstoneStore
import io.github.stopthinkingman.kirok.data.repo.claimUpload
import io.github.stopthinkingman.kirok.data.repo.holdForWifi
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.AudioPreparer
import io.github.stopthinkingman.kirok.network.stt.BridgeLocalSttClient
import io.github.stopthinkingman.kirok.network.stt.MaiTranscribeClient
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList

/** Networks of the acceptance criteria, through the real [NetworkPolicy]. */
internal enum class TestNet(private val active: NetworkPolicy.Net, private val all: List<NetworkPolicy.Net>) {
    WIFI(wifi, listOf(wifi, mobile)),
    ETHERNET(ethernet, listOf(ethernet)),
    UNMETERED_MOBILE(mobile, listOf(mobile)),
    MOBILE_VPN_NEXT_TO_WIFI(mobileVpn, listOf(mobileVpn, wifi, mobile));

    val route: NetworkRoute get() = NetworkPolicy.route(activeMetered = false, active = active, all = all)

    companion object {
        val BLOCKED = listOf(UNMETERED_MOBILE, MOBILE_VPN_NEXT_TO_WIFI)
        val ALLOWED = listOf(WIFI, ETHERNET)
    }
}

private val wifi = NetworkPolicy.Net(isVpn = false, isWifi = true, notMetered = true, validated = true)
private val ethernet = NetworkPolicy.Net(isVpn = false, isWifi = false, notMetered = true, validated = true, isEthernet = true)
private val mobile = NetworkPolicy.Net(isVpn = false, isWifi = false, notMetered = true, validated = true, isCellular = true)
private val mobileVpn = NetworkPolicy.Net(isVpn = true, isWifi = false, notMetered = true, validated = true, isCellular = true)

internal fun RecordedRequest.sends() = method == "POST" || method == "PUT"

/** "Wi‑Fi에서만": the network changes in the middle of a transcription. Requests are counted on MockWebServer. */
class WifiOnlyTranscribeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_765_000_000_000L
    private val chunk = 256 * 1024
    private val audioBytes = ByteArray(chunk * 2 + 1000) { (it % 251).toByte() }
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile private var net = TestNet.WIFI
    @Volatile private var wifiOnly = true
    /** Called with each request before it is answered (index from 0). */
    @Volatile private var onRequest: (Int, RecordedRequest) -> Unit = { _, _ -> }
    @Volatile private var override: (RecordedRequest) -> MockResponse? = { null }

    // ---- a small Gemini: files by name
    private val remoteFiles = linkedMapOf<String, Boolean>()
    private var uploads = 0
    private var interactions = 0

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
                requests += request
                onRequest(requests.size - 1, request)
                override(request)?.let { return it }
                val path = request.path.orEmpty()
                when {
                    path == "/upload/v1beta/files" -> MockResponse().setHeader("X-Goog-Upload-URL", server.url("/session").toString()).setBody("{}")
                    path == "/session" ->
                        if (request.getHeader("X-Goog-Upload-Command")!!.contains("finalize")) {
                            val name = "files/f${++uploads}"
                            remoteFiles[name] = true
                            MockResponse().setBody("""{"file":{"name":"$name","uri":"https://example.invalid/$name","state":"PROCESSING"}}""")
                        } else MockResponse()
                    path.startsWith("/v1beta/files/") -> {
                        val name = path.removePrefix("/v1beta/")
                        when {
                            name !in remoteFiles -> MockResponse().setResponseCode(403).setBody("{}")
                            request.method == "DELETE" -> { remoteFiles -= name; MockResponse().setBody("{}") }
                            else -> MockResponse().setBody("""{"name":"$name","uri":"https://example.invalid/$name","state":"ACTIVE"}""")
                        }
                    }
                    path == "/v1beta/interactions" -> MockResponse().setBody("""{"id":"int-${++interactions}","status":"in_progress"}""")
                    path.startsWith("/v1beta/interactions/") -> MockResponse().setBody(
                        """{"status":"completed","outputs":[{"type":"text","text":"안녕하세요"}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private val gate = SendGate { UploadPolicy.bridgeAllowed(net.route, wifiOnly) }
    private fun gemini() = GeminiTranscribeClient(
        OkHttpClient(), { "test-key" }, server.url("/").toString(), chunkSizeBytes = chunk,
        pollIntervalMs = 1, maxPollIntervalMs = 2, fileActivePollMs = 1, gate = gate,
    )
    private val audio = AudioSource("audio.m4a", "audio/mp4", audioBytes.size.toLong(), open = { ByteArrayInputStream(audioBytes) })
    private val options = TranscriptionOptions(durationMs = 60_000)

    /** The row and ledger steps of TranscribeWorker.processOne around the real client, stores in memory. */
    private inner class Queue(attempts: Int = 2) {
        var row = RecordingEntity(
            id = 1, mediaUri = "content://media/external/audio/media/1", displayName = "a.m4a", source = RecordingSource.VOICE,
            sizeBytes = audioBytes.size.toLong(), durationMs = 60_000, dateAddedSec = 1, state = RecordingState.QUEUED, attempts = attempts,
        )
        val costs = BudgetLedgerTest.FakeStore()
        val ledger = BudgetLedger(costs)
        val estimate = BudgetGuard().estimateMicros(60_000)
        var submitted: () -> Unit = {}
        var routeCheckOnSubmitting = true
        val store = object : TombstoneStore {
            override suspend fun <T> tx(block: suspend () -> T): T = block()
            override suspend fun getRaw(id: Long) = row
            override suspend fun put(e: RecordingEntity) { row = e }
            override suspend fun hasActiveUri(uri: String) = false
            override suspend fun tombstones() = emptyList<RecordingEntity>()
            override suspend fun deleteChildren(recordingId: Long) = Unit
            override suspend fun releaseBudget(recordingId: Long) = ledger.release(recordingId)
        }

        /** true = done, false = waits for Wi-Fi. The check before the claim is left out: the network changes after it. */
        suspend fun run(): Boolean {
            val rec = checkNotNull(TranscribeQueue.next(listOf(row), emptySet(), now)) { "not runnable: ${row.state}" }
            check(!TranscribeQueue.submissionUnknown(rec)) { "would be a lost response" }
            assertTrue(store.claimUpload(1, ledger, estimate, now) is BudgetDecision.Allowed) // room for exactly one
            val listener = object : TranscribeListener {
                override suspend fun onFileUploaded(remoteFileName: String) { row = row.copy(remoteFileName = remoteFileName) }
                override suspend fun onSubmitting() {
                    if (routeCheckOnSubmitting && !UploadPolicy.bridgeAllowed(net.route, wifiOnly)) throw WifiOnlyHoldException()
                    row = row.copy(state = RecordingState.TRANSCRIBING)
                    submitted()
                }
                override suspend fun onInteractionCreated(interactionId: String) {
                    row = row.copy(interactionId = interactionId, costMicros = estimate)
                    ledger.confirm(1, interactionId, 60_000, estimate, now)
                }
                override suspend fun onRemoteFileDeleted(remoteFileName: String) {
                    if (row.remoteFileName == remoteFileName) row = row.copy(remoteFileName = null)
                }
            }
            return try {
                val t = gemini().transcribe(audio, options, listener, TranscribeQueue.heldUpload(rec))
                assertEquals("안녕하세요", t.text.trim())
                row = row.copy(state = RecordingState.TRANSCRIBED, transcriptText = t.text, interactionId = null)
                true
            } catch (_: WifiOnlyHoldException) {
                assertNotNull(store.holdForWifi(1, ledger, now))
                false
            }
        }

        fun assertWaiting() {
            assertEquals(RecordingState.QUEUED, row.state)
            assertEquals(WifiWait.REASON, row.stateReason)
            assertEquals("a wait is not an attempt", 2, row.attempts)
            assertNull(row.interactionId)
            assertTrue("reservation given back", costs.rows.isEmpty())
        }

        fun assertDoneOnce() {
            assertEquals(RecordingState.TRANSCRIBED, row.state)
            assertEquals(2, row.attempts)
            assertEquals("billed once", listOf(estimate), costs.rows.map { it.costMicros })
            assertNotNull(costs.rows.single().interactionId)
            assertNull(row.remoteFileName)
            assertTrue("no orphan on Gemini: $remoteFiles", remoteFiles.isEmpty())
        }
    }

    private fun reset() { requests.clear(); remoteFiles.clear(); uploads = 0; interactions = 0; net = TestNet.WIFI; onRequest = { _, _ -> } }

    @Test fun networksOfTheCriteria() {
        TestNet.ALLOWED.forEach { assertEquals(it.name, NetworkRoute.WIFI, it.route) }
        TestNet.BLOCKED.forEach { assertEquals(it.name, NetworkRoute.UNMETERED_OTHER, it.route) }
    }

    /** The network changes at every possible point: before the first request and while each request is being answered. */
    @Test fun geminiSendsNothingMoreAfterTheChangeAndFinishesLater() = runBlocking {
        assertTrue(Queue().run())
        val all = requests.toList()
        assertEquals(5, all.count { it.sends() }) // start, three chunks, the transcription request
        val lastPost = all.indexOfLast { it.sends() }
        for (blocked in TestNet.BLOCKED) for (at in -1 until all.size) {
            val where = "$blocked after request $at"
            reset()
            val q = Queue()
            if (at < 0) net = blocked
            onRequest = { i, _ -> if (i == at) net = blocked }
            val finished = q.run()
            assertEquals(where, 0, requests.drop(at + 1).count { it.sends() })
            // An accepted transcription is still fetched (GET) on any network.
            assertEquals(where, at >= lastPost, finished)
            if (!finished) {
                q.assertWaiting()
                val uploaded = uploads
                assertEquals(where, uploaded, remoteFiles.size)
                assertEquals("$where: file kept for later", remoteFiles.keys.firstOrNull(), q.row.remoteFileName)
                onRequest = { _, _ -> }
                net = TestNet.ALLOWED[(at + 1) % 2]
                assertTrue(where, q.run())
                assertEquals("$where: uploaded once", 1, uploads)
                assertEquals("$where: submitted once", 1, interactions)
            }
            q.assertDoneOnce()
        }
    }

    /** The change falls between "submitted" in the DB and the request: still a wait, never a lost response. */
    @Test fun geminiHeldAfterTheRowSaysTranscribing() = runBlocking {
        for (checked in listOf(true, false)) {
            reset()
            val q = Queue()
            q.routeCheckOnSubmitting = checked
            q.submitted = { net = TestNet.UNMETERED_MOBILE }
            assertEquals(false, q.run())
            assertEquals(0, interactions)
            q.assertWaiting()
            q.submitted = {}
            net = TestNet.WIFI
            assertTrue(q.run())
            assertEquals(1, uploads)
            q.assertDoneOnce()
        }
    }

    @Test fun keptGeminiFileThatExpiredIsUploadedAgain() = runBlocking {
        val q = Queue()
        q.submitted = { net = TestNet.UNMETERED_MOBILE }
        assertEquals(false, q.run())
        remoteFiles.clear() // 48 h later: the Files API answers 403
        q.submitted = {}
        net = TestNet.WIFI
        assertTrue(q.run())
        assertEquals(2, uploads)
        q.assertDoneOnce()
    }

    @Test fun retryOfAFailedChunkIsHeldToo() = runBlocking {
        for (blocked in TestNet.BLOCKED) {
            reset()
            val q = Queue()
            override = { r -> if (r.path == "/session") MockResponse().setResponseCode(500) else null }
            try { q.run(); fail() } catch (e: GeminiException.Http) { assertTrue(e.retryable) }
            // What the worker does with it; then the network changes before the retry.
            q.row = q.row.copy(state = RecordingState.RETRYING, updatedAtMs = 0)
            override = { null }
            net = blocked
            val before = requests.count { it.sends() }
            assertEquals(false, q.run())
            assertEquals(before, requests.count { it.sends() })
            q.assertWaiting()
            net = TestNet.WIFI
            assertTrue(q.run())
            q.assertDoneOnce()
        }
    }

    /** Wi-Fi goes away and takes the connection with it: before the submission a wait, at the submission a lost response. */
    @Test fun lostConnectionBeforeTheSubmissionIsAWait() = runBlocking {
        assertTrue(Queue().run())
        val count = requests.indexOfFirst { it.path == "/v1beta/interactions" }
        for (at in 0..count) {
            reset()
            val q = Queue()
            onRequest = { i, _ -> if (i == at) net = TestNet.UNMETERED_MOBILE }
            override = { if (requests.size - 1 == at) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else null }
            if (at == count) {
                try { q.run(); fail() } catch (_: GeminiException.Network) { }
                assertTrue(TranscribeQueue.submissionUnknown(q.row)) // the user decides, as before
            } else {
                assertEquals("request $at", false, q.run())
                q.assertWaiting()
                assertEquals(0, requests.drop(at + 1).count { it.sends() })
                assertEquals("kept", remoteFiles.keys.firstOrNull(), q.row.remoteFileName)
                override = { null }
                net = TestNet.WIFI
                assertTrue(q.run())
                assertEquals("request $at: uploaded once", 1, uploads)
                q.assertDoneOnce()
            }
            override = { null }
        }
    }

    @Test fun switchOffSendsOnMobileAsBefore() = runBlocking {
        wifiOnly = false
        net = TestNet.UNMETERED_MOBILE
        val q = Queue()
        assertTrue(q.run())
        q.assertDoneOnce()
    }

    /** OkHttp repeats these by itself; the repeat is a new request and is refused at the wire. */
    @Test fun resendsByOkHttpAreAskedAboutToo() = runBlocking {
        val repeats: Map<String, () -> MockResponse> = mapOf(
            "307" to { MockResponse().setResponseCode(307).setHeader("Location", "/other") },
            "308" to { MockResponse().setResponseCode(308).setHeader("Location", "/other") },
            "408" to { MockResponse().setResponseCode(408) },
            "503" to { MockResponse().setResponseCode(503).setHeader("Retry-After", "0") },
            "dead connection" to { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) },
        )
        for ((name, answer) in repeats) for (method in listOf("POST", "PUT")) for (change in listOf(false, true)) {
            reset()
            var first = true
            override = { r -> if (r.sends() && first) { first = false; answer() } else MockResponse().setBody("ok") }
            val http = gate.install(OkHttpClient())
            // A pooled connection first: only its failure is repeated.
            http.newCall(Request.Builder().url(server.url("/ping")).build()).execute().close()
            onRequest = { _, r -> if (change && r.sends()) net = TestNet.UNMETERED_MOBILE }
            val call = http.newCall(Request.Builder().url(server.url("/x")).method(method, "내용".toRequestBody()).build())
            if (change) {
                try { call.execute().close(); fail("$name $method") } catch (_: WifiOnlyHoldException) { }
                assertEquals("$name $method", 1, requests.count { it.sends() })
            } else {
                call.execute().use { assertEquals("$name $method", 200, it.code) }
                assertEquals("$name $method is repeated by OkHttp", 2, requests.count { it.sends() })
            }
        }
    }

    /**
     * Wi-Fi goes away while the settings are still being read. The setting is read twice per request (before the call and
     * at the wire); at the second read nothing after it would catch a decision made with the old route.
     */
    @Test fun changeDuringASlowSettingsReadSendsNothing() = runBlocking {
        for (method in listOf("POST", "PUT")) for (slowRead in 1..2) {
            reset()
            var reads = 0
            val gate = SendGate {
                UploadPolicy.routeAllowedNow(
                    wifiOnly = { if (++reads == slowRead) { delay(20); net = TestNet.UNMETERED_MOBILE }; true },
                    route = { net.route },
                )
            }
            val http = gate.install(OkHttpClient())
            val request = Request.Builder().url(server.url("/x")).method(method, "내용".toRequestBody()).build()
            try { gate.check(request); http.newCall(request).execute().close(); fail("$method, read $slowRead") } catch (_: WifiOnlyHoldException) { }
            assertEquals("$method, read $slowRead", slowRead, reads)
            assertEquals("$method, read $slowRead", 0, requests.size)
        }
    }

    @Test fun unreadableSettingsRefuse() = runBlocking {
        val broken = SendGate { throw java.io.IOException("datastore") }
        val post = Request.Builder().url(server.url("/x")).post("a".toRequestBody()).build()
        try { broken.check(post); fail() } catch (_: WifiOnlyHoldException) { }
        try { broken.install(OkHttpClient()).newCall(post).execute().close(); fail() } catch (_: WifiOnlyHoldException) { }
        assertEquals(0, requests.size)
        broken.check(Request.Builder().url(server.url("/x")).build()) // GET
        broken.check(Request.Builder().url(server.url("/x")).delete().build())
    }

    // ---- the other engines

    @Test fun maiIsNotBookedWhenHeldAndRefundedWhenRefusedAtTheWire() = runBlocking {
        val wav = sampleAudio
        fun mai() = MaiTranscribeClient(OkHttpClient(), "k", preparer = AudioPreparer(tmp.root), testBase = server.url("/").toString().trimEnd('/'), gate = gate)
        val q = Queue()
        val calls = mutableListOf<String>()
        fun listener(onCreated: () -> Unit = {}) = object : TranscribeListener {
            override suspend fun onSubmitting() { calls += "submitting" }
            override suspend fun onInteractionCreated(interactionId: String) {
                calls += "created"
                q.row = q.row.copy(state = RecordingState.TRANSCRIBING, interactionId = interactionId, costMicros = q.estimate)
                q.ledger.confirm(1, interactionId, 60_000, q.estimate, now)
                onCreated()
            }
        }
        net = TestNet.UNMETERED_MOBILE
        q.store.claimUpload(1, q.ledger, q.estimate, now)
        try { mai().transcribe(wav, options, listener()); fail() } catch (_: WifiOnlyHoldException) { }
        assertTrue(calls.isEmpty())
        // Changes after the booking, before the request.
        net = TestNet.WIFI
        try { mai().transcribe(wav, options, listener { net = TestNet.UNMETERED_MOBILE }); fail() } catch (_: WifiOnlyHoldException) { }
        assertEquals(0, requests.size)
        assertNotNull(q.store.holdForWifi(1, q.ledger, now))
        assertEquals(0L, q.row.costMicros)
        q.assertWaiting()
    }

    @Test fun pcTranscriptionUploadIsHeldAndResumesTheSameJob() = runBlocking {
        override = { r ->
            when {
                r.path == "/v1/health" -> MockResponse().setBody("""{"capabilities":{"transcribe":true}}""")
                r.method == "POST" -> MockResponse().setBody("""{"status":"queued"}""")
                else -> MockResponse().setResponseCode(404).setBody("{}")
            }
        }
        fun pc() = BridgeLocalSttClient(OkHttpClient(), server.url("/").toString(), "tok", gate)
        val wav = AudioSource("a.m4a", "audio/mp4", 10, open = { ByteArrayInputStream(ByteArray(10)) })
        val q = Queue()
        val listener = object : TranscribeListener {
            override suspend fun onInteractionCreated(interactionId: String) {
                q.row = q.row.copy(state = RecordingState.TRANSCRIBING, interactionId = interactionId, remoteFileName = interactionId)
                q.ledger.confirm(1, interactionId, 60_000, 0, now)
                net = TestNet.MOBILE_VPN_NEXT_TO_WIFI
            }
        }
        try { pc().submit("u1", wav, options, listener); fail() } catch (_: WifiOnlyHoldException) { }
        assertEquals(0, requests.count { it.sends() })
        val held = q.store.holdForWifi(1, q.ledger, now)!!
        assertEquals(RecordingState.QUEUED, held.state)
        assertEquals("br:u1", held.interactionId) // asked first when Wi-Fi is back
        assertEquals(2, held.attempts)
        assertNull(TranscribeQueue.heldUpload(held)) // not a Gemini file
        // Resume asks with GET; the PC does not know it → submitted again under the same id.
        try { pc().resume(held.interactionId!!, held.remoteFileName, listener); fail() } catch (_: BridgeLocalSttClient.MissingJob) { }
    }

    @Test fun holdLeavesRowsItDoesNotOwn() {
        val row = Queue().row
        assertNull(TranscribeQueue.heldForWifi(row.copy(deletedAtMs = 1), now))
        assertNull(TranscribeQueue.heldForWifi(row.copy(state = RecordingState.NEEDS_ACTION), now))
        assertNull(TranscribeQueue.heldForWifi(row.copy(state = RecordingState.SKIPPED), now))
        assertNull(TranscribeQueue.heldForWifi(row.copy(state = RecordingState.SUMMARY_PENDING, transcriptText = "t"), now))
        // Only a file kept by a hold is continued; one of an interrupted run is cleaned up as before.
        assertNull(TranscribeQueue.heldUpload(row.copy(remoteFileName = "files/a")))
        assertNull(TranscribeQueue.heldUpload(row.copy(remoteFileName = "files/a", stateReason = WifiWait.REASON, state = RecordingState.RETRYING)))
        assertEquals("files/a", TranscribeQueue.heldUpload(row.copy(remoteFileName = "files/a", stateReason = WifiWait.REASON)))
    }
}

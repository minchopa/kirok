package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.BudgetDecision
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.repo.TombstoneStore
import io.github.stopthinkingman.kirok.data.repo.bookRequest
import io.github.stopthinkingman.kirok.data.repo.claimUpload
import io.github.stopthinkingman.kirok.data.repo.closeRequest
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.worker.RetryBook
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ConnectException
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * How often a recording really leaves for each engine: the clients of the app against a server that counts. What [World.process]
 * does is what `TranscribeWorker.throughSends` does.
 */
class EngineSendsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val open = mutableListOf<World>()
    private fun world(engine: SttEngineId, set: World.() -> Unit = {}) = World(engine, tmp.newFolder()).also { synchronized(open) { open += it } }.apply(set)
    @After fun close() = open.forEach { it.server.shutdown() }

    private val engines = listOf(SttEngineId.MAI_2_5, SttEngineId.GEMINI, SttEngineId.LOCAL_COHERE)
    private val mayBePaid = listOf(R.Code(503), R.Code(500), R.Code(408), R.Lost, R.CutOff)

    private sealed interface R {
        data object Ok : R
        data object Empty : R
        data object Unreadable : R
        /** It arrived, and no answer comes back. */
        data object Lost : R
        /** The answer breaks off. */
        data object CutOff : R
        data class Code(val code: Int, val body: String = "{}") : R
        /** No connection for it: nothing leaves. */
        data object Offline : R
        /** The run is stopped while the server has it. */
        data object Stopped : R
    }

    private class World(val engine: SttEngineId, val dir: File) {
        var now = 1_765_000_000_000L
        val replies = ArrayDeque<R>()
        var otherwise: R = R.Ok
        /** Arrival times of what may cost something. */
        val paid = mutableListOf<Long>()
        val jobs = mutableListOf<String>()
        /** Gemini: files there, and what the job says when it is asked. */
        val files = mutableSetOf<String>()
        val polls = ArrayDeque<MockResponse>()
        var pollsAsked = 0
        /** The PC still has the answer that got lost. */
        var pcKeeps = false
        var pcEnabled = true
        var again = true
        var budget = 100_000_000L
        var down = false
        var stop: () -> Unit = {}
        var step: (String) -> Unit = {}
        val pauses = mutableListOf<Long>()
        private var uploads = 0

        private fun answer(r: R): MockResponse = when (r) {
            R.Ok -> MockResponse().setBody(if (engine == SttEngineId.GEMINI) """{"id":"int-${paid.size}"}""" else DONE)
            R.Empty -> MockResponse().setBody(if (engine == SttEngineId.GEMINI) """{"id":"int-${paid.size}"}""" else """{"text":"","words":[]}""")
            R.Unreadable -> MockResponse().setBody("<html>")
            R.Lost -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            R.CutOff -> MockResponse().setBody(DONE.repeat(50)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            // OkHttp would repeat this one by itself.
            is R.Code -> MockResponse().setResponseCode(r.code).setBody(r.body).setHeader("Retry-After", "0")
            R.Stopped -> { stop(); MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
            R.Offline -> error("nothing leaves")
        }

        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = synchronized(paid) {
                    val path = request.path!!.substringBefore('?')
                    when {
                        request.method == "POST" && (path.endsWith("/audio/transcriptions") || path == "/v1beta/interactions" || path == "/v1/transcribe") -> {
                            paid += now
                            if (engine == SttEngineId.LOCAL_COHERE) jobs += Regex("idempotency_key\":\"([^\"]+)").find(request.body.readUtf8())!!.groupValues[1]
                            answer(replies.removeFirstOrNull() ?: otherwise)
                        }
                        path == "/v1/health" -> MockResponse().setBody("""{"capabilities":{"transcribe":$pcEnabled}}""")
                        path.startsWith("/v1/transcribe/") -> if (request.method == "GET" && pcKeeps) MockResponse().setBody(DONE) else MockResponse().setResponseCode(404)
                        path == "/upload/v1beta/files" -> MockResponse().setHeader("X-Goog-Upload-URL", url("/chunk").toString())
                        path == "/chunk" -> "files/f${++uploads}".let { files += it; MockResponse().setBody("""{"file":{"name":"$it","uri":"u","state":"ACTIVE"}}""") }
                        path.startsWith("/v1beta/files/") -> { files -= path.removePrefix("/v1beta/"); MockResponse().setBody("{}") }
                        path.startsWith("/v1beta/interactions/") -> { pollsAsked++; polls.removeFirstOrNull() ?: MockResponse().setBody(if (otherwise == R.Empty) """{"status":"completed","output_text":""}""" else """{"status":"completed","output_text":"안녕하세요"}""") }
                        else -> MockResponse().setResponseCode(500)
                    }
                }
            }
            start()
        }
        private val http = SHARED.newBuilder().readTimeout(5, TimeUnit.SECONDS).socketFactory(object : SocketFactory() {
            override fun createSocket(): Socket = if (down) throw ConnectException("down") else Socket()
            override fun createSocket(h: String?, p: Int) = error("no")
            override fun createSocket(h: String?, p: Int, l: java.net.InetAddress?, q: Int) = error("no")
            override fun createSocket(h: java.net.InetAddress?, p: Int) = error("no")
            override fun createSocket(h: java.net.InetAddress?, p: Int, l: java.net.InetAddress?, q: Int) = error("no")
        }).build()
        private val base = server.url("/").toString()

        /** Asked for every line of the log. */
        var tick: () -> Unit = {}
        val store get() = SendStore(File(dir, "sends"), { tick(); now })
        val retries get() = RetryBook(File(dir, "retry")) { now }
        var row = RecordingEntity(id = 1, mediaUri = "content://media/1", displayName = "a.wav", source = RecordingSource.VOICE,
            sizeBytes = 4, durationMs = 300_000, dateAddedSec = 1, state = RecordingState.QUEUED)
        val costs = BudgetLedgerTest.FakeStore()
        val ledger = BudgetLedger(costs)
        val rate = engine.microsPerMinute
        val books = object : TombstoneStore {
            override suspend fun <T> tx(block: suspend () -> T): T = block()
            override suspend fun getRaw(id: Long) = row
            override suspend fun put(e: RecordingEntity) { row = e }
            override suspend fun hasActiveUri(uri: String) = false
            override suspend fun tombstones() = emptyList<RecordingEntity>()
            override suspend fun deleteChildren(recordingId: Long) = Unit
            override suspend fun releaseBudget(recordingId: Long) = ledger.release(recordingId)
        }
        private val gemini get() = GeminiTranscribeClient(http, { "k" }, base, chunkSizeBytes = GeminiTranscribeClient.UPLOAD_GRANULARITY, pollIntervalMs = 1, maxPollIntervalMs = 1)

        private suspend fun clean(): Boolean {
            val name = row.remoteFileName ?: return true
            if (engine == SttEngineId.GEMINI) gemini.deleteFile(name)
            row = row.copy(remoteFileName = null)
            return true
        }

        private fun env() = object : SendRun.Env {
            private val sender: Sender = when (engine) {
                SttEngineId.GEMINI -> GeminiSender(gemini, clean = ::clean, fileName = { row.remoteFileName })
                SttEngineId.LOCAL_COHERE -> PcSender(BridgeLocalSttClient(http, base, "t"))
                else -> MaiSender(MaiTranscribeClient(http, "k", preparer = AudioPreparer(dir), testBase = base.trimEnd('/')))
            }
            override fun estimate(audioMs: Long) = BudgetGuard(rate).estimateMicros(audioMs)
            override suspend fun most() = AutoSend.most(again)
            override suspend fun turn(leftMs: Long, say: String?) {
                val d = books.claimUpload(1, ledger, budget, now, rate, leftMs, say) ?: throw SendRun.TakenAwayException()
                if (d is BudgetDecision.Exceeded) throw EngineException(d.messageKo)
                step("claimed")
            }
            override suspend fun book(ref: String, audioMs: Long, say: String?) = books.bookRequest(1, ledger, ref, audioMs, estimate(audioMs), say, now).also { step("booked") }
            override suspend fun close(ref: String, audioMs: Long, costMicros: Long, charge: Boolean, done: Boolean) {
                step("written")
                books.closeRequest(1, ledger, ref, audioMs, costMicros, charge, now, done)
                if (done) retries.clear(1)
                step("closed")
            }
            override suspend fun submitting() = step("submitting")
            override suspend fun pause(ms: Long) { pauses += ms; now += ms }
            override suspend fun matching() = Unit
            override fun log(line: String) = step("answered")
            override suspend fun result(job: String) = sender.result(job, files(object : TranscribeListener {}))
            override suspend fun recover(job: String) = sender.recover(job)
            override suspend fun send(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, job: String?) = sender.send(audio, options, files(listener), job)
            private fun files(to: TranscribeListener) = object : TranscribeListener by to {
                override suspend fun onFileUploaded(remoteFileName: String) { row = row.copy(remoteFileName = remoteFileName); step("uploaded") }
                override suspend fun onRemoteFileDeleted(remoteFileName: String) { row = row.copy(remoteFileName = null) }
                override suspend fun onInteractionCreated(interactionId: String) {
                    to.onInteractionCreated(interactionId)
                    down = replies.firstOrNull() == R.Offline
                    if (down) replies.removeFirst()
                    step("leaving")
                }
                override suspend fun onAccepted(job: String) { step("answered"); to.onAccepted(job); step("accepted") }
            }
        }

        suspend fun process() {
            val old = row.interactionId?.takeIf { !EngineRef.isRecorded(it) }
            if (old != null) { ledger.confirm(1, old, row.durationMs, BudgetGuard(rate).estimateMicros(row.durationMs), now); assertTrue(SendRun.adopt(1, old, 4, row.durationMs, "m", store)) }
            val cut = row.interactionId
            val env = env()
            if (cut != null && !SendRun.settle(1, cut, store, env)) return stop(TranscribeQueue.LOST_RESPONSE)
            assertTrue("nothing is taken for an answer that got lost", !TranscribeQueue.submissionUnknown(row))
            val way = SendRoute.of(1, store, engine, cut?.let(EngineRef::engineOf), false)
            assertTrue("$way", way.route != SendRoute.ASK && way.engine == engine)
            val job = SendRun.Job(MaiProvider.OPENROUTER.takeIf { engine == SttEngineId.MAI_2_5 }, AudioSource("a.wav", "audio/wav", 4, { "RIFF".byteInputStream() }),
                TranscriptionOptions(row.durationMs, listOf("키록")), "m", "m", engine)
            try {
                when (val r = SendRun(1, job, store, NoPieces, env, clock = { now }).run()) {
                    is SendRun.Result.Done -> {
                        val silent = r.transcript.text.isBlank()
                        row = row.copy(state = if (silent) RecordingState.SKIPPED else RecordingState.TRANSCRIBED, transcriptText = r.transcript.text.ifBlank { null }, interactionId = null, attempts = 0)
                        ledger.release(1)
                        store.delete(1)
                        clean()
                    }
                    SendRun.Result.Later -> row = row.copy(state = RecordingState.RETRYING, stateReason = AutoSend.LATER_REASON, updatedAtMs = now)
                }
            } catch (e: EngineException) {
                if (e.retryable && retries.again(1, row.attempts, e)) row = row.copy(state = RecordingState.RETRYING, stateReason = e.messageKo, attempts = row.attempts + 1, updatedAtMs = now)
                else stop(e.messageKo)
            } finally { down = false }
        }

        private suspend fun stop(reason: String) {
            if (store.progress(1, engine)?.accepted != true) row = row.copy(interactionId = null)
            row = row.copy(state = RecordingState.NEEDS_ACTION, stateReason = reason, updatedAtMs = now)
            if (row.interactionId == null) ledger.release(1)
            store.told(1); retries.clear(1)
            clean()
        }

        suspend fun drive() {
            repeat(400) {
                if (!TranscribeQueue.isRunnable(row)) return
                if (!TranscribeQueue.isDue(row, now)) now = TranscribeQueue.dueAtMs(row)
                try { coroutineScope { val run = async { process() }; stop = { run.cancel() }; run.await() } } catch (_: Death) { } catch (_: CancellationException) { }
            }
            error("never ends: ${row.state} ${row.stateReason}")
        }

        fun press() { store.told(1); retries.clear(1); row = row.copy(state = if (row.interactionId != null) RecordingState.TRANSCRIBING else RecordingState.QUEUED, attempts = 0, updatedAtMs = now) }
        val state get() = row.state
        val booked get() = costs.rows.filter { it.interactionId != null }

        private object NoPieces : SplitPieces {
            override suspend fun plan(id: Long, source: AudioSource) = error("up to seven minutes it goes whole")
            override suspend fun piece(id: Long, plan: SplitPlan, piece: Int, needed: List<Int>, source: AudioSource) = error("no")
        }
        private companion object {
            /** One set of threads for all of them. */
            val SHARED = OkHttpClient()
            const val DONE = """{"text":"안녕하세요","words":[{"word":"안녕하세요","start":0.1,"end":0.4}]}"""
        }
    }

    private fun World.check(what: String, sent: Int, end: RecordingState) {
        assertEquals("$engine $what: ${row.stateReason}", sent to end, paid.size to state)
        assertEquals("$engine $what: no reservation is left", booked.size, costs.rows.size)
        assertEquals("$engine $what: no file is left there", emptySet<String>(), files)
        if (end == RecordingState.TRANSCRIBED) assertEquals("안녕하세요", row.transcriptText)
    }

    @Test fun oncePerRecording() = runBlocking {
        for (e in engines) world(e).run { drive(); check("ok", 1, RecordingState.TRANSCRIBED); assertEquals(1, booked.size) }
    }

    @Test fun whatMayBePaidForGoesTwiceAndNoMore() = runBlocking {
        for (e in engines) for (r in mayBePaid) {
            world(e) { replies += r }.run {
                drive(); check("$r", 2, RecordingState.TRANSCRIBED)
                assertEquals("both are in the books", 2, booked.size)
                val wait = paid[1] - paid[0]
                if (r is R.Code && r.code >= 500) assertEquals(AutoSend.SOON_MS, wait) else assertTrue("$e $r $wait", wait >= AutoSend.LATER_MS)
                if (e == SttEngineId.LOCAL_COHERE) assertEquals("the PC can tell that it is the same", 1, jobs.toSet().size)
            }
            world(e) { otherwise = r }.run {
                drive(); check("always $r", 2, RecordingState.NEEDS_ACTION)
                press(); drive()
                check("asked for: counted anew", 4, RecordingState.NEEDS_ACTION)
            }
        }
    }

    @Test fun mixedFailuresAreOneCount() = runBlocking {
        for (e in engines) for ((a, b) in listOf(R.Code(503) to R.Lost, R.Lost to R.Code(500), R.Code(408) to R.Code(503), R.CutOff to R.Code(408)))
            world(e) { replies += listOf(R.Code(429), a, R.Offline, R.Code(429), b) }.run {
                drive()
                // The two refusals cost nothing and are not counted; without a connection nothing arrived.
                check("$a $b", 4, RecordingState.NEEDS_ACTION)
                assertEquals(2, booked.size)
            }
    }

    @Test fun neverAgainByItself() = runBlocking {
        for (e in engines) for (r in listOf(R.Unreadable, R.Code(400), R.Code(401), R.Code(403))) {
            // A refused form of the request leads Gemini's client to the next one, before anything is taken on.
            val forms = if (e == SttEngineId.GEMINI && r == R.Code(400)) world(e) { otherwise = r }.run { drive(); paid.size } else 1
            world(e) { otherwise = r }.run {
                drive(); check("$r", forms, RecordingState.NEEDS_ACTION)
                assertEquals("$e $r", if (r == R.Unreadable) 1 else 0, booked.size)
                otherwise = R.Ok; press(); drive()
                check("$r, asked for", forms + 1, RecordingState.TRANSCRIBED)
            }
        }
    }

    @Test fun whatCostsNothingIsTriedForTwoDays() = runBlocking {
        val hour = 3_600_000L
        engines.map { e -> async(Dispatchers.IO) {
            world(e) { repeat(20) { replies += R.Code(429); replies += R.Offline } }.run {
                drive(); check("40 times", 21, RecordingState.TRANSCRIBED); assertEquals(1, booked.size)
            }
            world(e) { otherwise = R.Code(429) }.run {
                val from = now
                drive()
                assertEquals("$e", RecordingState.NEEDS_ACTION, state)
                assertTrue("$e ${(now - from) / hour}", now - from in 48 * hour..49 * hour)
                assertEquals(emptyList<Any>(), costs.rows); assertEquals(emptySet<String>(), files)
            }
        } }.awaitAll()
        world(SttEngineId.LOCAL_COHERE) { pcEnabled = false }.run {
            repeat(10) { process(); assertEquals(RecordingState.RETRYING, state); now = TranscribeQueue.dueAtMs(row) }
            pcEnabled = true
            drive(); check("the PC is on again", 1, RecordingState.TRANSCRIBED)
        }
        world(SttEngineId.LOCAL_COHERE) { repeat(3) { replies += R.Code(503, """{"error":{"code":"transcribe_disabled"}}""") } }.run {
            drive(); check("switched off there", 4, RecordingState.TRANSCRIBED); assertEquals(1, booked.size)
        }
    }

    @Test fun switchedOffItGoesOnce() = runBlocking {
        for (e in engines) for (r in mayBePaid) {
            world(e) { again = false; replies += r }.run {
                drive(); check("off $r", 1, RecordingState.NEEDS_ACTION)
                press(); drive(); check("off $r, asked for", 2, RecordingState.TRANSCRIBED)
            }
            // While it waits for its second time.
            if (r == R.Lost) world(e) { replies += r }.run { process(); again = false; drive(); check("off meanwhile", 1, RecordingState.NEEDS_ACTION) }
            // In the seconds before it leaves again, or while it is made ready.
            for (at in listOf("claimed", "submitting")) world(e) { replies += r; step = { if (it == at && paid.size == 1) again = false } }.run {
                drive(); check("$r, off at $at", 1, RecordingState.NEEDS_ACTION); assertEquals("$e $r $at", 1, booked.size)
            }
        }
        for (e in engines) world(e) { again = false; replies += listOf(R.Code(429), R.Offline) }.run { drive(); check("free ones go on", 2, RecordingState.TRANSCRIBED) }
    }

    @Test fun theBudgetStopsTheSecond() = runBlocking {
        for (e in listOf(SttEngineId.MAI_2_5, SttEngineId.GEMINI)) for (r in mayBePaid) world(e) { replies += r; budget = rate * 5 * 3 / 2 }.run {
            drive(); check("budget $r", 1, RecordingState.NEEDS_ACTION)
            assertTrue(row.stateReason!!, "예산" in row.stateReason!!)
        }
    }

    /** Killed or stopped at any step, and once more at any later one. */
    @Test fun whereverItDiesItGoesTwiceAtMostAndIsNotLost() = runBlocking {
        val points = listOf("claimed", "uploaded", "submitting", "booked", "leaving", "answered", "accepted", "written", "closed")
        val geminiOnly = setOf("uploaded", "accepted")
        val cases = engines.flatMap { e ->
            val here = if (e == SttEngineId.GEMINI) points else points - geminiOnly
            listOf(listOf(R.Ok), listOf(R.Code(503)), listOf(R.Lost)).flatMap { s -> here.flatMap { a -> (here + null).map { b -> Triple(e, s, a to b) } } }
        }
        cases.map { (e, script, deaths) -> async(Dispatchers.IO.limitedParallelism(6)) {
            val (first, second) = deaths
            val w = World(e, File(tmp.root, "$e-${script.hashCode()}-$first-$second").apply { mkdirs() }).apply { replies += script }
            var left = listOfNotNull(first, second)
            w.step = { if (left.firstOrNull() == it) { left = left.drop(1); throw Death(it) } }
            w.drive()
            val what = "$e $script $first $second"
            assertTrue("$what: ${w.paid.size}", w.paid.size <= AutoSend.MAX)
            assertTrue("$what ${w.state}", w.state == RecordingState.TRANSCRIBED || w.state == RecordingState.NEEDS_ACTION)
            if (w.state == RecordingState.NEEDS_ACTION) { w.step = {}; w.replies.clear(); w.press(); w.drive() }
            assertEquals(what, RecordingState.TRANSCRIBED, w.state)
            assertEquals(what, emptySet<String>(), w.files)
            w.server.shutdown()
        } }.awaitAll()
        for (e in engines) world(e) { otherwise = R.Stopped }.run {
            drive(); check("stopped with it out", 2, RecordingState.NEEDS_ACTION)
            otherwise = R.Ok; press(); drive(); check("asked for", 3, RecordingState.TRANSCRIBED)
        }
    }

    /** Gemini works by itself once it has the recording: asking for the result is no second time. */
    @Test fun aJobGeminiHasTakenOnIsOnlyAskedFor() = runBlocking {
        val g = SttEngineId.GEMINI
        world(g) { repeat(30) { polls += MockResponse().setResponseCode(if (it % 2 == 0) 503 else 429) } }.run {
            drive(); check("asked for 30 times", 1, RecordingState.TRANSCRIBED); assertEquals(31, pollsAsked)
        }
        // Even with the switch off and no budget left.
        world(g) { polls += MockResponse().setResponseCode(503) }.run { process(); again = false; budget = 0; drive(); check("no budget", 1, RecordingState.TRANSCRIBED) }
        for (over in listOf(MockResponse().setBody("""{"status":"failed"}"""), MockResponse().setResponseCode(404), MockResponse().setBody("""{"status":"completed"}""")))
            world(g) { polls += over }.run {
                drive(); check("over", 1, RecordingState.NEEDS_ACTION); assertEquals("it may have cost something", 1, booked.size)
                press(); drive(); check("over, asked for", 2, RecordingState.TRANSCRIBED)
            }
        // The key was taken back meanwhile: the job stays, and costs nothing to ask for.
        world(g) { polls += MockResponse().setResponseCode(401) }.run {
            drive(); assertEquals(RecordingState.NEEDS_ACTION, state)
            press(); drive(); check("with the key again", 1, RecordingState.TRANSCRIBED)
        }
    }

    @Test fun anAnswerThePcStillHasIsFetched() = runBlocking {
        world(SttEngineId.LOCAL_COHERE) { replies += R.Lost; pcKeeps = true }.run { drive(); check("kept", 1, RecordingState.TRANSCRIBED) }
    }

    @Test fun nothingSaidIsAnEnd() = runBlocking {
        for (e in engines) world(e) { otherwise = R.Empty }.run {
            drive(); check("empty", 1, RecordingState.SKIPPED)
            assertEquals(1, booked.size)
        }
    }

    /** Wherever the process ends while an old job is taken over, Gemini is only asked for its result. */
    @Test fun takingOverAnOldJobMayBeCutOffAnywhere() = runBlocking {
        fun old(set: World.() -> Unit) = world(SttEngineId.GEMINI) {
            row = row.copy(state = RecordingState.TRANSCRIBING, interactionId = "int-old", remoteFileName = "files/old"); files += "files/old"; set()
        }
        var deaths = 0
        for (n in 1..4) old { var left = n; tick = { if (--left == 0) { deaths++; throw Death("line $n") } } }.run {
            drive(); check("cut off at line $n", 0, RecordingState.TRANSCRIBED)
            assertEquals("line $n: one charge", listOf("int-old"), booked.map { it.interactionId }); assertTrue("asking is free", pollsAsked in 1..2)
        }
        assertTrue("$deaths", deaths >= 3)
        for (at in listOf("written", "closed")) old { var left = true; step = { if (left && it == at) { left = false; throw Death(at) } } }.run {
            drive(); check(at, 0, RecordingState.TRANSCRIBED); assertEquals(1, booked.size)
        }
        // A log that says it left, and not that Gemini took it on.
        old { store.start(1, SendHead(bytes = 4, durationMs = row.durationMs, model = "m", terms = emptyList()), engine).let {
            store.append(1, it, SendProgress.Event(SendProgress.Kind.SEND, 0, "int-old", to = engine.name, job = "int-old"), engine) } }.run {
            drive(); check("half a log", 0, RecordingState.TRANSCRIBED); assertEquals(1, booked.size)
        }
    }

    /** Under way when the app was updated. What had stopped before that stays stopped. */
    @Test fun requestsOfTheVersionBefore() = runBlocking {
        world(SttEngineId.GEMINI) { row = row.copy(state = RecordingState.TRANSCRIBING, interactionId = "int-old", remoteFileName = "files/old"); files += "files/old" }.run {
            drive(); check("only asked for", 0, RecordingState.TRANSCRIBED); assertEquals(1, booked.size)
        }
        world(SttEngineId.LOCAL_COHERE) { row = row.copy(state = RecordingState.TRANSCRIBING, interactionId = "br:old"); otherwise = R.Lost }.run {
            drive(); check("the first was before the update", 1, RecordingState.NEEDS_ACTION)
        }
        for (e in engines) world(e) { row = row.copy(state = RecordingState.NEEDS_ACTION, stateReason = "x") }.run { drive(); check("stopped", 0, RecordingState.NEEDS_ACTION) }
    }
}

package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.diarize.DiarizeApply
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.data.diarize.DiarizeState
import io.github.stopthinkingman.kirok.data.diarize.TranscriptKey
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.AudioPreparer
import io.github.stopthinkingman.kirok.network.stt.MaiProvider
import io.github.stopthinkingman.kirok.network.stt.MaiSpeakers
import io.github.stopthinkingman.kirok.network.stt.MaiTranscribeClient
import io.github.stopthinkingman.kirok.network.stt.ModelCatalog
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import io.github.stopthinkingman.kirok.network.stt.ondevice.PostDiarizer
import io.github.stopthinkingman.kirok.network.stt.ondevice.RustDecodeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Separation of stored transcripts from the queue to the released summary, with the phone faked and everything else real. */
class PostDiarizerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val x = SeparationDb()
    private val heavy = Mutex()
    private lateinit var dir: File
    private lateinit var spool: PcmSpool
    private val env = Phone()

    @Before fun setUp() { dir = File(tmp.root, "stt-pcm"); spool = PcmSpool(dir) }
    @After fun close() = x.close()

    private fun diarizer(jobs: DiarizeJobs = x.jobs) = PostDiarizer(jobs, DiarizeApply(x.db, jobs, x.guesses) { x.now }, spool, env, heavy)
    private var foreground = true
    private val shown = mutableListOf<String>()
    private suspend fun drain(d: PostDiarizer = diarizer()) = d.drain { name, _ -> shown += name; foreground }

    private inner class Phone : PostDiarizer.Env {
        var on = true; var chargeOnlyLong = false; var restoring = false
        var models = true; var charging = true; var percent = 100
        var durationMs = 60_000L; var audio = true
        var heap = PostDiarizer.Heap(512L shl 20, 40L shl 20)
        var stop = PostDiarizer.Stop.SYSTEM
        var decode: suspend (Long, Boolean, PcmSpool.Writer) -> Unit = { _, _, w -> w.write(FloatArray(16_000)) }
        var native: () -> List<DiarizationRules.Segment>? = {
            listOf(DiarizationRules.Segment(0, 9_000, 0), DiarizationRules.Segment(9_000, 60_000, 1))
        }
        var openNow = 0
        val asked = mutableListOf<Int>()
        val summariesWhenNamed = mutableListOf<Int>()
        val identified = mutableListOf<Long>(); val waits = mutableListOf<Pair<Long, DiarizeState>>()
        val again = mutableListOf<Long>(); val finished = mutableListOf<Pair<String, Int>>()

        override suspend fun settings() = PostDiarizer.Settings(on, chargeOnlyLong, restoring)
        var looking: () -> Unit = {}
        override suspend fun source(id: Long): PostDiarizer.Source? {
            looking()
            if (x.db.count("SELECT COUNT(*) FROM recordings WHERE id = ? AND deletedAtMs IS NULL", id) == 0L) return null
            return PostDiarizer.Source("녹음 $id", durationMs, x.transcript(id), DiarizeApply.hasUserSpeakers(x.db, id), audio)
        }
        override fun open(): PostDiarizer.Separator? {
            if (!models) return null
            openNow++
            return object : PostDiarizer.Separator {
                override fun process(audio: FloatArray, people: Int) = native().also { asked += people }
                override fun close() { openNow-- }
            }
        }
        override fun power() = PostDiarizer.Power(charging, percent)
        /** Counted as used until it is collected. */
        var garbage = 0L; var collected = 0
        override fun heap() = PostDiarizer.Heap(heap.max, heap.used + garbage)
        override fun collect() { collected++; garbage = 0 }
        override suspend fun decode(id: Long, mediaCodecOnly: Boolean, out: PcmSpool.Writer) = decode.invoke(id, mediaCodecOnly, out)
        override fun stopCause() = stop
        var naming: () -> Unit = {}
        override suspend fun identify(id: Long) {
            assertTrue("names come after the speakers", x.transcript(id).diarized)
            naming()
            kotlinx.coroutines.yield()
            identified += id
            summariesWhenNamed += x.summaryEnv.enqueued.size
        }
        override suspend fun releaseSummary(id: Long) { x.summaries.releaseSummary(id) }
        override suspend fun waiting(id: Long, state: DiarizeState) { waits += id to state }
        override suspend fun again(id: Long) { assertFalse("the new worker would find it busy", heavy.isLocked); again += id }
        override suspend fun done(id: Long, name: String, speakers: Int) { finished += name to speakers }
    }

    private fun held(id: Long = 1) { x.recording(id); x.queue(id, holdUntilMs = x.now + 99_999_999) }
    private fun files() = dir.listFiles().orEmpty().map { it.name }
    private fun status(id: Long = 1) = x.job(id).let { it.state to it.reason }
    private fun summaries() = x.summaryEnv.enqueued.map { it.first }

    @Test fun speakersThenNamesThenOneSummary() = runBlocking {
        held()
        drain()
        assertEquals("DONE" to 1, x.job(1).let { it.state to it.speakersRev })
        assertEquals(listOf("speaker_1", "speaker_2"), x.transcript(1).speakers)
        assertEquals(listOf(1L), env.identified)
        assertEquals("the names are there before the summary starts", listOf(0), env.summariesWhenNamed)
        assertEquals(listOf("녹음 1" to 2), env.finished)
        assertEquals("one summary, made from the transcript with speakers", listOf(1L), summaries())
        assertEquals(emptyList<String>(), files())
        assertEquals(0, env.openNow)
        assertFalse(x.jobs.isRunning(1))
        drain()
        assertEquals(listOf(1L), summaries())
    }

    @Test fun everyReasonToSkipReleasesTheSummaryAndKeepsTheTranscript() = runBlocking {
        fun case(id: Long, want: String, set: () -> Unit, reset: () -> Unit) = runBlocking {
            held(id); set(); drain(); reset()
            assertEquals("SKIPPED" to want, status(id))
            assertEquals(x.plain, x.transcript(id))
            assertEquals(want, listOf(id), summaries().filter { it == id })
        }
        case(1, "OFF", { env.on = false }, { env.on = true })
        case(2, "NO_AUDIO", { env.audio = false }, { env.audio = true })
        case(3, "TOO_LONG", { env.durationMs = 3 * 3_600_000L }, { env.durationMs = 60_000 })
        case(4, "NO_MEMORY", { env.heap = PostDiarizer.Heap(512L shl 20, 505L shl 20) }, { env.heap = PostDiarizer.Heap(512L shl 20, 40L shl 20) })
        case(5, "HAS_NAMES", { x.edit(5, 0, speaker = "speaker_1") }, {})
        case(6, "NO_SPEAKERS", { env.native = { emptyList() } }, {})
        env.native = { null }
        held(7); drain()
        assertEquals("FAILED" to "FAILED", status(7))
        assertEquals(listOf(7L), summaries().filter { it == 7L })
        assertEquals("nothing started for the first five", listOf("녹음 6", "녹음 7"), shown)
        assertEquals(emptyList<String>(), files())
        assertEquals(0, env.openNow)
    }

    @Test fun aMissingModelWaitsButTheSummaryDoesNot() = runBlocking {
        held(); env.models = false
        drain()
        assertEquals("WAIT_MODEL" to "NO_MODEL", status())
        assertEquals(listOf(1L), summaries())
        env.models = true
        x.jobs.wake(DiarizeState.WAIT_MODEL)
        drain()
        assertEquals("DONE", x.job(1).state)
        assertEquals("not a second one", listOf(1L), summaries())
    }

    @Test fun withoutTheForegroundNothingStarts() = runBlocking {
        held(); foreground = false
        drain()
        assertEquals("WAIT_FOREGROUND" to 0, x.job(1).let { it.state to it.attempts })
        assertEquals(emptyList<Long>(), summaries())
        assertEquals(emptyList<String>(), files())
        assertEquals(0, env.openNow)
        foreground = true
        x.jobs.wake(DiarizeState.WAIT_FOREGROUND)
        drain()
        assertEquals("DONE", x.job(1).state)
        assertEquals(listOf(1L), summaries())
    }

    @Test fun batteryRules() = runBlocking {
        env.charging = false
        suspend fun starts(id: Long, minutes: Int, percent: Int): Boolean {
            held(id); env.durationMs = minutes * 60_000L; env.percent = percent
            drain()
            return x.job(id).state == "DONE"
        }
        assertFalse(starts(1, 29, 19)); assertTrue(starts(2, 29, 20))
        assertFalse(starts(3, 30, 49)); assertTrue(starts(4, 30, 50))
        env.chargeOnlyLong = true
        assertFalse(starts(5, 30, 100)); assertTrue(starts(6, 29, 20))
        assertFalse("unknown level", starts(7, 1, -1))
        assertEquals(setOf(1L, 3L, 5L, 7L), env.waits.filter { it.second == DiarizeState.WAIT_CHARGE }.map { it.first }.toSet())
        env.charging = true
        assertTrue(starts(8, 90, 1))
    }

    @Test fun aBrokenDecoderIsTriedOnceMoreTheOtherWay() = runBlocking {
        held()
        val ways = mutableListOf<Boolean>()
        env.decode = { _, codec, w -> ways += codec; w.write(FloatArray(800)); if (!codec) throw RustDecodeException("x") else w.write(FloatArray(800)) }
        drain()
        assertEquals(listOf(false, true), ways)
        assertEquals("DONE", x.job(1).state)
    }

    @Test fun audioThatDisappearsMeanwhileIsAReason() = runBlocking {
        held()
        env.decode = { _, _, _ -> env.audio = false; throw java.io.FileNotFoundException() }
        drain()
        assertEquals("SKIPPED" to "NO_AUDIO", status())
        assertEquals(listOf(1L), summaries())
        assertEquals(emptyList<String>(), files())
    }

    @Test fun deletedWhileRunning() = runBlocking {
        held()
        env.native = { x.db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 1"); listOf(DiarizationRules.Segment(0, 9, 0)) }
        drain()
        assertEquals(x.plain, x.transcript(1))
        assertEquals(emptyList<Long>(), summaries())
        assertEquals(emptyList<String>(), files())
        assertFalse(x.jobs.isRunning(1))
        assertEquals("not stuck at running, and no attempt used", "QUEUED" to 0, x.job(1).let { it.state to it.attempts })
        // Undone.
        x.db.exec("UPDATE recordings SET deletedAtMs = NULL WHERE id = 1")
        env.native = { listOf(DiarizationRules.Segment(0, 60_000, 0)) }
        drain()
        assertEquals("DONE", x.job(1).state)
        assertEquals(listOf(1L), summaries())
    }

    @Test fun aNewTranscriptDuringTheRunIsSeparatedByTheSameWorker() = runBlocking {
        held()
        var first = true
        val normal = env.native
        env.native = { if (first) { first = false; held2() }; normal() }
        drain()
        assertEquals("DONE" to 1, x.job(1).let { it.state to it.attempts })
        assertEquals("once for the transcript that counts", 1L, x.rev(1))
        assertEquals(listOf(1L), summaries())
    }

    private fun held2() = x.queue(1, holdUntilMs = x.now + 99_999_999)

    /** The native call goes on although the worker was stopped; what it returns must not be stored. */
    private fun stopDuringNative(stop: PostDiarizer.Stop) = runBlocking {
        env.stop = stop
        val job = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { drain() }
        val normal = env.native
        env.native = { job.cancel(); normal() }
        job.join()
        env.native = normal
        assertTrue(job.isCancelled)
        assertEquals("not stored", x.plain, x.transcript(1))
        assertEquals(0L, x.rev(1))
        assertEquals(emptyList<String>(), files())
        assertFalse(x.jobs.isRunning(1))
        assertFalse("the next one can start", heavy.isLocked)
        assertEquals(0, env.openNow)
    }

    @Test fun stoppedByTheSystemStartsOverOnceThenEnds() = runBlocking {
        held()
        stopDuringNative(PostDiarizer.Stop.SYSTEM)
        assertEquals("QUEUED" to 1, x.job(1).let { it.state to it.attempts })
        assertEquals(listOf(1L), env.again)
        assertEquals(emptyList<Long>(), summaries())
        stopDuringNative(PostDiarizer.Stop.SYSTEM)
        assertEquals("FAILED" to "INTERRUPTED", status())
        assertEquals("not a third time", listOf(1L), env.again)
        assertEquals(listOf(1L), summaries())
        // The button.
        assertTrue(x.jobs.request(1, TranscriptKey.of(x.plain)))
        drain()
        assertEquals("DONE" to 1, x.job(1).let { it.state to it.attempts })
        assertEquals(listOf(1L), summaries())
    }

    @Test fun theDailyLimitEndsWithItsReason() = runBlocking {
        held()
        stopDuringNative(PostDiarizer.Stop.TIME_LIMIT)
        assertEquals("FAILED" to "TIME_LIMIT", status())
        assertEquals(listOf(1L), summaries())
        assertEquals(emptyList<Long>(), env.again)
    }

    @Test fun cancelledEndsAndARestoreDoesNotCount() = runBlocking {
        held()
        stopDuringNative(PostDiarizer.Stop.RESTORE)
        assertEquals("QUEUED" to 0, x.job(1).let { it.state to it.attempts })
        assertEquals(emptyList<Long>(), summaries())
        stopDuringNative(PostDiarizer.Stop.CANCELLED)
        assertEquals("SKIPPED" to "CANCELLED", status())
        assertEquals(listOf(1L), summaries())
    }

    /** The works of the others have come and gone while this one ran. */
    @Test fun aStoppedWorkerLeavesNoQueueBehind() = runBlocking {
        for (stop in listOf(PostDiarizer.Stop.SYSTEM, PostDiarizer.Stop.TIME_LIMIT, PostDiarizer.Stop.RESTORE, PostDiarizer.Stop.CANCELLED)) {
            x.db.exec("DELETE FROM diarize_jobs"); x.db.exec("UPDATE recordings SET transcriptRev = 0"); env.again.clear()
            if (x.db.count("SELECT COUNT(*) FROM recordings") == 0L) { x.recording(1); x.recording(2) }
            x.queue(1); x.queue(2)
            stopDuringNative(stop)
            val next = if (stop == PostDiarizer.Stop.SYSTEM || stop == PostDiarizer.Stop.RESTORE) 1L else 2L
            assertEquals("$stop", listOf(next), env.again)
        }
        // While the restore runs nothing starts; its end starts the queue.
        x.queue(1); x.queue(2); env.again.clear()
        val native = env.native
        env.native = { env.restoring = true; native() }
        stopDuringNative(PostDiarizer.Stop.RESTORE)
        assertEquals(emptyList<Long>(), env.again)
        assertEquals(listOf("QUEUED", "QUEUED"), listOf(1L, 2L).map { x.job(it).state })
    }

    @Test fun aStopAfterTheSpeakersAreStoredCostsNothing() = runBlocking {
        held()
        val job = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { drain() }
        env.naming = { job.cancel() }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("DONE", x.job(1).state)
        assertEquals(listOf(1L), env.identified)
        assertEquals("notification and the PC's copy", listOf("녹음 1" to 2), env.finished)
        assertEquals(listOf(1L), summaries())
    }

    @Test fun theButtonPressedWhileTheAutomaticRunIsTurnedDownIsKept() = runBlocking {
        held(); env.on = false
        var pressed = false
        env.looking = { if (!pressed) { pressed = true; x.jobs.request(1, TranscriptKey.of(x.plain)) } }
        drain()
        assertEquals("DONE" to true, x.job(1).let { it.state to it.manual })
        assertEquals(listOf(1L), summaries())
    }

    @Test fun killedWhileRunningThenCompletedAfterTheRestart() = runBlocking {
        held()
        // The process of this one dies: its row says RUNNING and its file stays.
        DiarizeJobs(x.db) { x.now }.claim(1)
        spool.open(PcmSpool.postKey(1)).use { it.write(FloatArray(100)) }
        assertEquals(1, files().size)
        x.jobs.repair(); spool.sweepPost(x.jobs::isRunning)
        assertEquals(emptyList<String>(), files())
        drain()
        assertEquals("DONE" to 2, x.job(1).let { it.state to it.attempts })
        assertEquals(listOf(1L), summaries())
    }

    @Test fun killedTwiceEndsAtTheStart() = runBlocking {
        held()
        repeat(2) { DiarizeJobs(x.db) { x.now }.claim(1); x.jobs.repair() }
        assertEquals("FAILED" to "INTERRUPTED", status())
        x.summaries.repair()
        assertEquals(listOf(1L), summaries())
    }

    @Test fun aBusyPhoneIsNotWaitedForAndTheHolderTakesTheQueue() = runBlocking {
        held(1); held(2)
        heavy.lock() // an on-device transcription, for an hour
        withTimeout(5_000) { drain() }
        assertEquals("QUEUED" to 0, x.job(1).let { it.state to it.attempts })
        assertEquals("no second notification meanwhile", emptyList<String>(), shown)
        // The hold still ends on its own.
        x.now += DiarizeJobs.START_WAIT_MS
        x.summaries.releaseDue()
        assertEquals(listOf(1L, 2L), summaries())
        heavy.unlock()
        drain()
        assertEquals(listOf("DONE", "DONE"), listOf(1L, 2L).map { x.job(it).state })
        assertEquals("no second summary", listOf(1L, 2L), summaries())
    }

    @Test fun aJobAddedWhileAnotherRunsIsTakenByTheSameWorker() = runBlocking {
        held(1)
        val started = CompletableDeferred<Unit>(); val go = CompletableDeferred<Unit>()
        env.decode = { id, _, w -> if (id == 1L) { started.complete(Unit); go.await() }; w.write(FloatArray(800)) }
        val first = async { drain() }
        started.await()
        held(2)
        withTimeout(5_000) { drain() }
        assertEquals("one at a time", "QUEUED", x.job(2).state)
        // A sweep of the on-device engine or the start-up leaves the file that is being written.
        spool.sweepExcept("0b6f5e1c-2a3d-4e5f-9a8b-7c6d5e4f3a2b"); spool.sweepPost(x.jobs::isRunning)
        assertEquals(listOf("post-1.pcm.part"), files())
        go.complete(Unit)
        first.await()
        assertEquals(listOf("DONE", "DONE"), listOf(1L, 2L).map { x.job(it).state })
    }

    @Test fun waitingForTheDecoderCanBeCancelled() = runBlocking {
        held(); env.stop = PostDiarizer.Stop.CANCELLED
        val started = CompletableDeferred<Unit>()
        env.decode = { _, _, w -> w.write(FloatArray(100)); started.complete(Unit); awaitCancellation() }
        val job = launch { drain() }
        started.await()
        withTimeout(5_000) { job.cancelAndJoin() }
        assertEquals("SKIPPED" to "CANCELLED", status())
        assertEquals(emptyList<String>(), files())
        assertFalse(heavy.isLocked)
    }

    @Test fun aRestoreStopsTheQueue() = runBlocking {
        held(); env.restoring = true
        drain()
        assertEquals("QUEUED" to 0, x.job(1).let { it.state to it.attempts })
    }

    @Test fun theButtonRunsWhereTheAutomaticRunStaysAway() = runBlocking {
        x.recording(1, state = "DONE"); x.edit(1, 0, speaker = "speaker_1"); x.alias(1, "speaker_1", "가람")
        env.on = false
        x.jobs.request(1, TranscriptKey.of(x.plain))
        drain()
        assertEquals("DONE", x.job(1).state)
        assertFalse("speaker_1" in x.transcript(1).speakers)
        assertEquals("a summary that is there stays as it is", emptyList<Long>(), summaries())
    }

    @Test fun whenTheSummaryWaits() = runBlocking {
        x.recording(1)
        val d = diarizer()
        assertTrue(d.shouldHold(1, x.plain))
        assertEquals("the models are let go", 0, env.openNow)
        assertFalse("has speakers", d.shouldHold(1, x.plain.copy(words = x.plain.words.map { it.copy(speaker = "A") }, diarized = true)))
        assertFalse("no word times", d.shouldHold(1, Transcript("글")))
        assertFalse("has its own step", d.shouldHold(1, x.plain.copy(engine = "ondevice:sense-voice")))
        env.models = false; assertFalse("no model", d.shouldHold(1, x.plain)); env.models = true
        env.on = false; assertFalse("off", d.shouldHold(1, x.plain)); env.on = true
        env.durationMs = 3 * 3_600_000L; assertFalse("too long", d.shouldHold(1, x.plain)); env.durationMs = 60_000
        env.heap = PostDiarizer.Heap(512L shl 20, 505L shl 20); assertFalse("no memory", d.shouldHold(1, x.plain))
        env.heap = PostDiarizer.Heap(512L shl 20, 40L shl 20)
        env.audio = false; assertFalse("no recording", d.shouldHold(1, x.plain)); env.audio = true
        x.alias(1, "speaker_1", "가람"); assertFalse("named speakers", d.shouldHold(1, x.plain))
        // 30 minutes to start and twice 0.40 of the length.
        assertEquals(1_000L + 30 * 60_000 + 48 * 60_000, PostDiarizer.holdUntil(1_000, 60 * 60_000))
        assertNull(x.jobs.get(1))
    }

    // ---- one long recording after another (an hour is 230 MB of samples in a heap of 512)

    @Test fun twoLongRecordingsInARowAreBothSeparated() = runBlocking {
        env.durationMs = 60 * 60_000L; env.heap = PostDiarizer.Heap(512L shl 20, 60L shl 20)
        val native = env.native
        env.native = { native().also { env.garbage = 230L shl 20 } } // the samples of the one that has just ended
        held(1); held(2); held(3)
        drain()
        assertEquals(List(3) { "DONE" to null }, listOf(1L, 2L, 3L).map(::status))
        assertEquals("each summary once, with its speakers", listOf(1L, 2L, 3L), summaries())
        assertEquals("only when it looked like too little", 2, env.collected)
    }

    @Test fun whatARunningSeparationHoldsDoesNotCountForTheNextOne() = runBlocking {
        env.durationMs = 60 * 60_000L; env.heap = PostDiarizer.Heap(512L shl 20, 300L shl 20)
        x.recording(1)
        assertFalse("nothing runs: it is really short", diarizer().shouldHold(1, x.plain))
        heavy.lock()
        assertTrue("its turn comes when that one is over", diarizer().shouldHold(1, x.plain))
        assertTrue("and MAI is not asked for the speakers", diarizer().phone(env.durationMs).fits)
        env.durationMs = 3 * 3_600_000L; assertFalse("too long stays too long", diarizer().shouldHold(1, x.plain))
        heavy.unlock()
        // Short of memory for real, the job ends and lets its summary go.
        env.durationMs = 60 * 60_000L; held(2); drain()
        assertEquals("SKIPPED" to "NO_MEMORY", status(2)); assertEquals(listOf(2L), summaries())
    }

    // ---- recordings that MAI is not asked to separate

    /** The request MAI gets for a recording of [ms] and what it answers, with the limits the worker sets. */
    private suspend fun mai(azure: Boolean, ms: Long): Pair<Boolean, Transcript> = MockWebServer().use { server ->
        env.durationMs = ms
        val words = """{"text":"하나","offsetMilliseconds":0,"durationMilliseconds":400},{"text":"둘","offsetMilliseconds":9500,"durationMilliseconds":400}"""
        server.enqueue(MockResponse().setBody(
            if (azure) """{"combinedPhrases":[{"text":"하나 둘"}],"phrases":[{"text":"하나 둘","words":[$words]}]}"""
            else """{"text":"하나 둘","words":[{"word":"하나","start":0,"end":0.4},{"word":"둘","start":9.5,"end":9.9}]}"""))
        val client = MaiTranscribeClient(OkHttpClient(), "tok-123", if (azure) MaiProvider.AZURE else MaiProvider.OPENROUTER,
            "https://speech.cognitiveservices.azure.com", AudioPreparer(tmp.root), server.url("/").toString().trimEnd('/'))
        val max = MaiSpeakers.maxMs(client.caps.diarizeMaxMs, diarizer().phone(ms))
        val t = client.transcribe(sampleAudio, TranscriptionOptions(ms, diarizeMaxMs = max), Submission())
        ("diariz" in server.takeRequest().body.readUtf8()) to t
    }

    @Test fun aLongRecordingFromMaiGetsItsSpeakersHere() = runBlocking {
        for ((id, azure) in listOf(1L to true, 2L to false)) {
            val (asked, t) = mai(azure, 16 * 60_000L)
            assertFalse("MAI is not asked", asked)
            assertFalse(t.diarized)
            assertEquals(emptyList<String>(), t.speakers)
            assertTrue(PostDiarizer.eligible(t))
            x.recording(id, t = t)
            assertTrue("the summary waits for the speakers", diarizer().shouldHold(id, t))
            x.jobs.put(id, TranscriptKey.of(t), DiarizeState.QUEUED, holdUntilMs = PostDiarizer.holdUntil(x.now, env.durationMs))
            assertEquals("QUEUED", x.job(id).state)
            drain()
            assertEquals("DONE", x.job(id).state)
            assertEquals(listOf("speaker_1", "speaker_2"), x.transcript(id).speakers)
            assertEquals(t.text, x.transcript(id).text)
        }
    }

    @Test fun maiIsAskedForSpeakersUnlessThisPhoneFindsThem() = runBlocking {
        val limit = ModelCatalog.BUILTIN_MAI.diarizeMaxMs!!
        for (azure in listOf(true, false)) {
            suspend fun asked(ms: Long) = mai(azure, ms).first
            // Ready: up to and including 15 minutes.
            assertTrue(asked(14 * 60_000L))
            assertTrue(asked(MaiSpeakers.PHONE_READY_MAX_MS))
            assertFalse(asked(MaiSpeakers.PHONE_READY_MAX_MS + 1))
            // Not ready: as before, up to the model's own limit.
            env.models = false; assertTrue(asked(16 * 60_000L)); assertTrue(asked(limit)); env.models = true
            env.on = false; assertTrue(asked(16 * 60_000L)); assertTrue(asked(limit)); env.on = true
            // Ready, but the check before a run turns this recording away: no one would find its speakers.
            env.heap = PostDiarizer.Heap(512L shl 20, 505L shl 20)
            assertTrue(asked(16 * 60_000L)); assertTrue(asked(limit))
            env.heap = PostDiarizer.Heap(512L shl 20, 40L shl 20)
        }
        assertEquals("the models are let go", 0, env.openNow)
        env.durationMs = 60_000L
    }

    // ---- "다시 나누기"

    private fun again(people: Int = 3) { assertTrue(x.jobs.requestAgain(1, TranscriptKey.of(x.plain), people)) }

    @Test fun separatedAgainWithTheNumberAskedForAndNoSummary() = runBlocking {
        held(); drain()
        assertEquals(listOf(1L), summaries())
        again(8)
        env.percent = 1; env.charging = false; env.durationMs = 60_000
        drain()
        assertEquals("the same conditions", "WAIT_CHARGE" to 8, x.job(1).let { it.state to it.people })
        env.charging = true; x.jobs.wake(DiarizeState.WAIT_CHARGE)
        x.db.exec("UPDATE recordings SET state = 'DONE' WHERE id = 1")
        drain()
        assertEquals("DONE" to 2, x.job(1).let { it.state to it.speakersRev })
        assertEquals("0: what the setting says", listOf(0, 8), env.asked)
        assertEquals("names are looked for again", listOf(1L, 1L), env.identified)
        assertEquals("no other summary", listOf(1L), summaries())
        assertEquals("DONE", x.state(1))
    }

    @Test fun whateverGoesWrongTheFirstResultStays() = runBlocking {
        held(); drain()
        val first = x.transcript(1)
        fun case(state: String, reason: String, set: () -> Unit, reset: () -> Unit) = runBlocking {
            again(); set(); drain(); reset()
            assertEquals(state to reason, status())
            assertEquals(reason, first, x.transcript(1))
            assertEquals(1 to 1L, x.job(1).speakersRev to x.rev(1))
        }
        val native = env.native
        case("SKIPPED", "NO_AUDIO", { env.audio = false }, { env.audio = true })
        case("SKIPPED", "NO_SPEAKERS", { env.native = { emptyList() } }, { env.native = native })
        case("FAILED", "FAILED", { env.native = { null } }, { env.native = native })
        case("SKIPPED", "HAS_NAMES", { x.alias(1, "speaker_1", "가람") }, { x.db.exec("DELETE FROM speaker_aliases") })
        again()
        stopAgain(PostDiarizer.Stop.SYSTEM); assertEquals("QUEUED", x.job(1).state)
        stopAgain(PostDiarizer.Stop.SYSTEM); assertEquals("FAILED" to "INTERRUPTED", status())
        assertEquals(first, x.transcript(1))
        assertEquals(listOf(1L), summaries())
    }

    private fun stopAgain(stop: PostDiarizer.Stop) = runBlocking {
        env.stop = stop
        val job = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { drain() }
        val normal = env.native
        env.native = { job.cancel(); normal() }
        job.join(); env.native = normal
    }

    @Test fun onlySpeakersFoundOnThePhone() {
        val t = x.plain.copy(diarized = true, words = x.plain.words.map { it.copy(speaker = "speaker_1") })
        assertFalse("from the cloud", PostDiarizer.again(t))
        assertTrue(PostDiarizer.again(t.copy(diarizedBy = Transcript.BY_DEVICE)))
        assertTrue("the on-device engine's own step", PostDiarizer.again(t.copy(engine = "ondevice:sense")))
        assertFalse(PostDiarizer.again(x.plain.copy(engine = "ondevice:sense")))
    }
}

package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.DiarizeJobEntity
import io.github.stopthinkingman.kirok.data.diarize.DiarizeApply
import io.github.stopthinkingman.kirok.data.diarize.DiarizeReason
import io.github.stopthinkingman.kirok.data.diarize.DiarizeState
import io.github.stopthinkingman.kirok.data.diarize.EvidenceShift
import io.github.stopthinkingman.kirok.data.diarize.SpeakerIds
import io.github.stopthinkingman.kirok.data.diarize.TranscriptKey
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.summaries.PcResend
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import io.github.stopthinkingman.kirok.network.stt.ondevice.PostDiarizer
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttModelManager
import io.github.stopthinkingman.kirok.ui.detail.SeparationRules
import io.github.stopthinkingman.kirok.ui.detail.SeparationRules.Action
import io.github.stopthinkingman.kirok.worker.Notifications
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class SeparationRulesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val t = SeparationDb().use { it.plain }.copy(diarizeNote = "이유")
    private fun job(state: DiarizeState, reason: DiarizeReason? = null) = DiarizeJobEntity(1, state.name, reason = reason?.name)
    private fun line(
        job: DiarizeJobEntity? = null, t: Transcript = this.t, model: ModelState = ModelState.Ready, supported: Boolean = true, audio: Boolean = true,
    ) = SeparationRules.line(t, job, 20 * 60_000L, supported, model, 34_000_000, audio).let { it.text to it.action }

    @Test fun theSpeakerLineSaysWhatHappens() {
        assertEquals("이유" to Action.RUN, line())
        assertEquals("기기에서 화자 분리 중 · 약 9분" to null, line(job(DiarizeState.RUNNING)))
        assertEquals("충전기를 연결하면 화자를 나눕니다" to null, line(job(DiarizeState.WAIT_CHARGE)))
        assertEquals("앱을 열어 두면 화자 분리를 시작합니다", line(job(DiarizeState.WAIT_FOREGROUND)).first)
        assertEquals("화자 분리를 기다리는 중" to null, line(job(DiarizeState.QUEUED)))
        assertEquals("기기에서 화자 분리하려면 모델(약 34MB)이 필요합니다" to Action.GET_MODEL, line(job(DiarizeState.WAIT_MODEL), model = ModelState.Absent))
        assertEquals("화자 분리 모델을 받는 중" to null, line(job(DiarizeState.WAIT_MODEL), model = ModelState.Downloading(1, 2)))
        assertEquals("망함" to Action.GET_MODEL, line(model = ModelState.Failed("망함")))
        for (r in DiarizeReason.entries) for (s in listOf(DiarizeState.SKIPPED, DiarizeState.FAILED)) assertEquals(r.text to Action.RUN, line(job(s, r)))
        assertEquals("화자 분리 실행" to "화자 분리 모델 받기", Action.RUN.label to Action.GET_MODEL.label)
    }

    @Test fun noButtonWhereItCannotRun() {
        assertNull("no word times", line(t = Transcript("글", diarizeNote = "이유")).second)
        assertNull("its own step", line(t = t.copy(engine = "ondevice:x")).second)
        assertEquals("this build has no models", "이유" to null, line(job(DiarizeState.WAIT_MODEL), supported = false, model = ModelState.Absent))
        assertNull("no recording", line(audio = false).second)
    }

    @Test fun heldAndOutdatedSummaries() {
        val held = job(DiarizeState.QUEUED).copy(holdSummary = true)
        assertEquals("화자 분리 후 요약합니다 · 약 9분", SeparationRules.held(RecordingState.SUMMARY_PENDING, held, 20 * 60_000L))
        fun waits(s: DiarizeState) = SeparationRules.held(RecordingState.SUMMARY_PENDING, held.copy(state = s.name), 20 * 60_000L)
        assertEquals("no minutes while nothing runs", "화자 분리 후 요약합니다", waits(DiarizeState.WAIT_FOREGROUND))
        assertEquals("what to do, not only what waits", "충전기를 연결하면 화자를 나눈 뒤 요약합니다", waits(DiarizeState.WAIT_CHARGE))
        val charge = held.copy(state = DiarizeState.WAIT_CHARGE.name)
        assertEquals("said once", "아직 화자를 나누지 않았습니다", SeparationRules.withoutSpeakersYet("충전기", charge))
        assertEquals("the status is gone with the summary", "충전기", SeparationRules.withoutSpeakersYet("충전기", charge.copy(summaryReleased = true)))
        assertEquals("다른 줄", SeparationRules.withoutSpeakersYet("다른 줄", held))
        assertNull(SeparationRules.held(RecordingState.SUMMARY_PENDING, held.copy(summaryReleased = true), 1))
        assertNull(SeparationRules.held(RecordingState.SUMMARIZING, held, 1))
        assertNull(SeparationRules.held(RecordingState.SUMMARY_PENDING, null, 1))
        assertTrue(SeparationRules.withoutSpeakers(0, true, 1))
        assertFalse(SeparationRules.withoutSpeakers(1, true, 1))
        assertFalse(SeparationRules.withoutSpeakers(0, false, 1))
        assertFalse(SeparationRules.withoutSpeakers(0, true, null))
        assertEquals("화자 반영해 다시 요약", SeparationRules.RESUMMARIZE)
        assertEquals("회의 화자 3명을 구분했습니다", Notifications.speakersFoundText("회의", 3))
    }

    @Test fun aNewSpeakerNeverTakesAUsedLabel() {
        assertEquals("speaker_1", SpeakerIds.next(emptyList()))
        assertEquals("speaker_7", SpeakerIds.next(listOf("speaker_5", "speaker_6")))
        // "3" is shown as "화자 3" as well.
        assertEquals("speaker_4", SpeakerIds.next(listOf("3", "A")))
    }

    @Test fun relabelPicksTheLongestSpeakerOfAWholeUtterance() {
        val words = listOf(100L, 100L, 500L).fold(listOf<io.github.stopthinkingman.kirok.data.model.TranscriptWord>()) { l, d ->
            val at = l.lastOrNull()?.endMs ?: 0; l + io.github.stopthinkingman.kirok.data.model.TranscriptWord("w", at, at + d)
        }
        val r = DiarizeApply.relabel(Transcript("w w w", words), listOf("a", "a", "b"), setOf(0), emptySet())
        assertEquals("by time, not by number of words", 1, r.speakers.size)
        assertEquals(r, DiarizeApply.relabel(Transcript("w w w", words), listOf("b", "b", "b"), emptySet(), emptySet()))
        val none = DiarizeApply.relabel(Transcript("w w w", words), listOf(null, null, "b"), setOf(0), emptySet())
        assertEquals(listOf("speaker_1", "speaker_1", "speaker_1"), none.words.map { it.speaker })
    }

    @Test fun evidenceMovesOnlyWhenEveryUtteranceIsStillThere() {
        assertNull(EvidenceShift.map(listOf(0, 4), listOf(0, 4)))
        assertEquals(mapOf(0 to 0, 1 to 2), EvidenceShift.map(listOf(0, 4), listOf(0, 2, 4)))
        assertNull("another transcript", EvidenceShift.map(listOf(0, 5), listOf(0, 2, 4)))
        val e = listOf(io.github.stopthinkingman.kirok.data.model.EvidenceRef("todo", 0, u = listOf(1)))
        SeparationDb().use { x ->
            // Sent as three utterances; the speakers cut the first in two while the summary was being made.
            val now = x.json(DiarizeApply.relabel(x.plain, "aabbbbbbaaaa".map { it.toString() }, emptySet(), emptySet()))
            assertEquals(listOf(2), EvidenceShift.move(e, listOf(0, 4, 8), now).single().u)
            assertEquals(e, EvidenceShift.move(e, listOf(0, 4, 8), x.json(x.plain)))
            assertEquals(e, EvidenceShift.move(e, null, now))
        }
        assertNull(EvidenceShift.apply("not json", mapOf(0 to 1)))
        assertNull(EvidenceShift.apply("""{"title":"t"}""", mapOf(0 to 1)))
    }

    @Test fun thePcIsBroughtUpToDateOnlyWhereItSavedBefore() {
        fun wanted(saved: Boolean = true, excluded: Boolean = false, call: Boolean = false, sinks: Boolean = true, summary: Int? = 0, speakers: Int? = 1) =
            PcResend.wanted(saved, excluded, call, sinks, summary, speakers)
        assertTrue(wanted())
        assertFalse(wanted(saved = false)); assertFalse(wanted(excluded = true)); assertFalse(wanted(call = true)); assertFalse(wanted(sinks = false))
        assertFalse("no summary yet", wanted(summary = null))
        assertFalse("the summary had the speakers", wanted(summary = 1))
        assertFalse(wanted(speakers = null))
    }

    @Test fun spoolFilesOfSeparationsAreKeptWhileRunningOnly() {
        val dir = File(tmp.root, "s"); val spool = PcmSpool(dir)
        for (id in listOf(1L, 2L)) spool.open(PcmSpool.postKey(id)).use { it.write(FloatArray(4)); it.finish() }
        spool.open(PcmSpool.postKey(3)).use { it.write(FloatArray(4)) }
        File(dir, "post-x.pcm").writeText("")
        spool.sweepExcept("0b6f5e1c-2a3d-4e5f-9a8b-7c6d5e4f3a2b")
        assertEquals(4, dir.listFiles()!!.size)
        spool.sweepPost { it == 2L }
        assertEquals(listOf("post-2.pcm"), dir.list()!!.toList())
        spool.delete(PcmSpool.postKey(2))
        assertEquals(0, dir.list()!!.size)
    }

    /** The unit tests of both builds run this against the catalog that build ships. */
    @Test fun thisBuildShipsBothSeparationModels() {
        val c = SttCatalog.parse(File("src/main/assets/stt-catalog.json").readText())!!
        for (flavor in listOf("play", "github")) assertFalse("no catalog of its own", File("src/$flavor/assets/stt-catalog.json").exists())
        assertEquals(2, SttModelManager.DIARIZE_MODELS.size)
        for (id in SttModelManager.DIARIZE_MODELS) {
            val s = c.support(id)!!
            assertTrue(s.downloadBytes > 0 && s.requiredFiles.isNotEmpty())
        }
        assertTrue(SttModelManager.DIARIZE_MODELS.sumOf { c.support(it)!!.downloadBytes } in 25_000_000L..45_000_000L)
    }

    @Test fun powerAndEstimate() {
        assertTrue(DiarizationRules.powerOk(3_600_000, charging = true, percent = -1, chargeOnlyLong = true))
        assertEquals(1, DiarizationRules.separateMinutes(5_000))
        for (s in DiarizationRules.Skip.entries) PostDiarizer.reasonOf(s)
    }

    /** Measured on the test tablet (minutes of recording to seconds of separating): never announced shorter, nor much longer. */
    @Test fun theTimeAnnouncedIsNotShorterThanMeasured() {
        for ((minutes, seconds) in listOf(6 to 180, 20 to 502, 60 to 26 * 60 + 30)) {
            val said = DiarizationRules.separateMinutes(minutes * 60_000L)
            assertTrue("$minutes minutes: said $said", said * 60 >= seconds && said * 60 <= seconds * 1.15 + 60)
        }
        assertEquals("a recording of 5:58", 3, DiarizationRules.separateMinutes(358_000))
        assertEquals("고른 사람 수로 이 기기에서 다시 나눕니다. 약 3분 걸리고, 끝날 때까지 지금 화자는 그대로입니다.", SeparationRules.againText(358_000))
    }

    /** §4.1: no request leaves the phone between the stored transcript and its speakers. */
    @Test fun separationSendsNothing() = runBlocking {
        val server = MockWebServer()
        var done = false
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse = when {
                r.path == "/upload/v1beta/files" -> MockResponse().setHeader("X-Goog-Upload-URL", server.url("/u").toString()).setBody("{}")
                r.path == "/u" -> MockResponse().setBody("""{"file":{"name":"files/a","uri":"https://example.invalid/v1beta/files/a","mimeType":"audio/mp4","state":"ACTIVE"}}""")
                r.path == "/v1beta/interactions" -> { done = true; MockResponse().setBody("""{"id":"i","status":"in_progress"}""") }
                r.path == "/v1beta/interactions/i" && done -> MockResponse().setBody(
                    """{"id":"i","status":"completed","outputs":[{"type":"text","text":"하나 둘","annotations":[
                       {"type":"word_info","word_info":{"text":"하나","start_offset":"0.0s","end_offset":"1.0s"}},
                       {"type":"word_info","word_info":{"text":"둘","start_offset":"5.0s","end_offset":"6.0s"}}]}]}""",
                )
                else -> MockResponse().setBody("""{"name":"files/a","state":"ACTIVE"}""")
            }
        }
        server.start()
        try {
            val got = GeminiTranscribeClient(http = OkHttpClient(), apiKey = { "k" }, baseUrl = server.url("/").toString(), pollIntervalMs = 1, maxPollIntervalMs = 2, fileActivePollMs = 1)
                .transcribe(AudioSource("a.m4a", "audio/mp4", 4) { ByteArrayInputStream(ByteArray(4)) }, TranscriptionOptions(durationMs = 20 * 60_000L))
            assertFalse(got.diarized)
            SeparationDb().use { x ->
                x.recording(1, t = got)
                x.jobs.put(1, TranscriptKey.of(got), DiarizeState.QUEUED)
                val before = server.requestCount
                assertTrue(before > 0)
                val env = object : PostDiarizer.Env {
                    override suspend fun settings() = PostDiarizer.Settings(on = true, chargeOnlyLong = false, restoring = false)
                    override suspend fun source(id: Long) = PostDiarizer.Source("a", 20 * 60_000L, x.transcript(id), userSpeakers = false, hasAudio = true)
                    override fun open() = object : PostDiarizer.Separator {
                        override fun process(audio: FloatArray, people: Int) = listOf(DiarizationRules.Segment(0, 2_000, 0), DiarizationRules.Segment(4_000, 7_000, 1))
                        override fun close() = Unit
                    }
                    override fun power() = PostDiarizer.Power(true, 100)
                    override fun heap() = PostDiarizer.Heap(512L shl 20, 1)
                    override fun collect() = Unit
                    override suspend fun decode(id: Long, mediaCodecOnly: Boolean, out: PcmSpool.Writer) = out.write(FloatArray(1_600))
                    override fun stopCause() = PostDiarizer.Stop.SYSTEM
                    override suspend fun identify(id: Long) = Unit
                    override suspend fun releaseSummary(id: Long) = Unit
                    override suspend fun waiting(id: Long, state: DiarizeState) = Unit
                    override suspend fun again(id: Long) = Unit
                    override suspend fun done(id: Long, name: String, speakers: Int) = Unit
                }
                PostDiarizer(x.jobs, x.apply, PcmSpool(File(tmp.root, "p")), env, kotlinx.coroutines.sync.Mutex()).drain { _, _ -> true }
                assertEquals("DONE", x.job(1).state)
                assertEquals(2, x.transcript(1).speakers.size)
                assertEquals(before, server.requestCount)
            }
        } finally {
            server.shutdown()
        }
    }

    // ---- "다시 나누기"
    private val split = Transcript("a b", listOf(io.github.stopthinkingman.kirok.data.model.TranscriptWord("a", 0, 1, "speaker_1")), diarized = true, diarizedBy = Transcript.BY_DEVICE)
    private fun again(t: Transcript = split, job: DiarizeJobEntity? = null, model: ModelState = ModelState.Ready, audio: Boolean = true, user: SeparationRules.UserWork? = null, supported: Boolean = true) =
        SeparationRules.again(t, job, 600_000, supported, model, 1, audio, user)
    private fun asked(state: DiarizeState, reason: DiarizeReason? = null) = DiarizeJobEntity(1, state.name, reason = reason?.name, people = 3, speakersRev = 1)

    @Test fun againOnlyForSpeakersFoundHereAndNotWorkedOn() {
        assertEquals(SeparationRules.Action.AGAIN, again()!!.action)
        assertEquals("the on-device engine's own", SeparationRules.Action.AGAIN, again(split.copy(diarizedBy = null, engine = "ondevice:x"))!!.action)
        assertNull("cloud", again(split.copy(diarizedBy = null)))
        assertNull("assigned by hand: taking a name away would not help", again(user = SeparationRules.UserWork.ASSIGNED))
        // Only the names are in the way: why, and what to do.
        val named = again(user = SeparationRules.UserWork.NAMED)!!
        assertEquals("이름을 정한 화자가 있어 다시 나눌 수 없어요. 이름을 지우면 다시 나눌 수 있어요." to null, named.text to named.action)
        assertNull(again(split.copy(diarizedBy = null), user = SeparationRules.UserWork.NAMED)); assertNull(again(supported = false, user = SeparationRules.UserWork.NAMED))
        assertEquals("원본 녹음이 없어 화자를 다시 나눌 수 없습니다", again(audio = false, user = SeparationRules.UserWork.NAMED)!!.text)
        assertNull(again(supported = false))
        assertEquals("a reason instead of the button", "원본 녹음이 없어 화자를 다시 나눌 수 없습니다" to null, again(audio = false)!!.let { it.text to it.action })
    }

    /** The native call of a stopped separation may return after a short restore is over. */
    @Test fun aRestoreIsTheReasonAlsoWhenItIsOverFirst() {
        val pauses = io.github.stopthinkingman.kirok.worker.RestorePauses()
        pauses.pause()
        val running = pauses.watch()
        assertFalse("an earlier one", running())
        pauses.pause()
        assertTrue(running()); assertFalse("the next worker", pauses.watch()())
    }

    @Test fun againWhileItWaitsOrRunsOnlyTheState() {
        for (s in listOf(DiarizeState.QUEUED, DiarizeState.RUNNING, DiarizeState.WAIT_CHARGE, DiarizeState.WAIT_FOREGROUND)) {
            val l = again(job = asked(s))!!
            assertNull("$s", l.action)
            assertEquals("$s: ${l.text}", true, "3명으로 다시 나" in l.text)
        }
        assertEquals("충전기를 연결하면 3명으로 다시 나눕니다", again(job = asked(DiarizeState.WAIT_CHARGE))!!.text)
        assertEquals(SeparationRules.Action.GET_MODEL, again(job = asked(DiarizeState.WAIT_MODEL), model = ModelState.Absent)!!.action)
        assertEquals("the models are asked for when it waits", SeparationRules.Action.AGAIN, again(model = ModelState.Absent)!!.action)
        assertEquals(SeparationRules.Action.AGAIN, again(job = asked(DiarizeState.DONE))!!.action)
        val failed = again(job = asked(DiarizeState.FAILED, DiarizeReason.INTERRUPTED))!!
        assertEquals("다시 나누지 못해 전 결과를 그대로 두었습니다 · 화자 분리가 여러 번 중단되었습니다" to SeparationRules.Action.AGAIN, failed.text to failed.action)
    }

    @Test fun wordsForTheOldSummary() {
        assertEquals(SeparationRules.OLD_SUMMARY, SeparationRules.oldSummary(DiarizeJobEntity(1, "DONE")))
        assertEquals(SeparationRules.OLD_SPEAKERS_SUMMARY, SeparationRules.oldSummary(asked(DiarizeState.DONE)))
        assertEquals(listOf(2, 3, 8, 8), listOf(1, 2, 7, 9).map(SeparationRules::suggested))
    }

    /** After the download the row no longer asks for it. */
    @Test fun theModelRowSaysWhatThereIs() {
        fun row(s: ModelState) = io.github.stopthinkingman.kirok.ui.common.SpeakerModelText.of(s, 32).let { it.title to it.state }
        val line = io.github.stopthinkingman.kirok.ui.common.SpeakerModelText::line
        assertEquals("화자 분리 모델" to "준비됨", row(ModelState.Ready))
        assertEquals("화자 분리 모델 · 준비됨", line(ModelState.Ready))
        assertEquals("화자 분리 모델 받기" to "약 32MB", row(ModelState.Absent))
        assertEquals("화자 분리 모델 받기", line(ModelState.Absent))
        assertEquals("화자 분리 모델 다시 받기" to "저장 공간이 부족합니다", row(ModelState.Failed("저장 공간이 부족합니다")))
        assertEquals("화자 분리 모델 받는 중" to "5 / 32MB", row(ModelState.Downloading(5_000_000, 32_000_000)))
        for (s in listOf(ModelState.Queued, ModelState.Verifying, ModelState.Extracting)) assertEquals("화자 분리 모델 받는 중", row(s).first)
        assertEquals("Wi‑Fi에 연결되면 받습니다", row(ModelState.WaitingWifi).second)
    }
}

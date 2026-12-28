package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.stt.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import kotlin.math.abs

/** Cutting a recording: where, that nothing is lost or doubled at the cuts, and the files the pieces are kept in. */
class SplitAudioTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Loud for [on] steps, then quiet for [off], over and over; with a little noise so that no two steps are the same. */
    private fun levels(steps: Int, on: Int = 170, off: Int = 20, loud: Float = -20f, quiet: Float = -55f): FloatArray {
        val r = Random(1)
        return FloatArray(steps) { (if (it % (on + off) < on) loud else quiet) + r.nextFloat() }
    }

    // ---- where

    @Test fun inTheMiddleOfTheLongestPause() {
        val l = levels(3000)
        for (i in 1000 until 1040) l[i] = -55f
        assertEquals(SplitCuts.Cut(1020L * 320, true).at.toDouble(), SplitCuts.near(l, 0, 3000, 1500).at.toDouble(), 3.0 * 320)
        assertTrue(SplitCuts.near(l, 0, 3000, 1500).pause)
        // Of equal ones the nearest.
        val even = FloatArray(3000) { if (it % 200 < 175) -20f else -50f }
        assertEquals(1587L * 320, SplitCuts.near(even, 0, 3000, 1600).at)
        // Single quiet steps all over set the floor, but are no pause.
        fun with(quiet: IntRange) = FloatArray(3000) { if (it in quiet || it % 8 == 0) -50f else -20f }
        assertEquals("300 ms are enough, a step less is not", true to false,
            SplitCuts.near(with(700 until 715), 0, 3000, 1500).pause to SplitCuts.near(with(700 until 714), 0, 3000, 1500).pause)
    }

    @Test fun quietIsWhatIsQuietThere() {
        for (shift in listOf(-15f, 0f, 15f)) {
            val l = levels(3000, quiet = -40f).map { it + shift }.toFloatArray()
            val cut = SplitCuts.near(l, 0, 3000, 1500)
            assertTrue(cut.pause && l[(cut.at / 320).toInt()] < -30 + shift)
        }
    }

    @Test fun withoutAPauseWhereItIsLeastLoud() {
        val l = FloatArray(3000) { -20f + it % 3 }
        for (i in 2000 until 2015) l[i] = -22f
        val cut = SplitCuts.near(l, 0, 3000, 1500)
        assertFalse(cut.pause)
        assertEquals(2007L, cut.at / 320)
        assertEquals("all the same: as planned", 1500.0, SplitCuts.near(FloatArray(3000) { -70f }, 0, 3000, 1500).at / 320.0, 8.0)
    }

    @Test fun everyPieceIsWithinSixMinutesAndNothingIsLeftOut() {
        val r = Random(7)
        val minute = 60L * 16_000
        for (minutes in listOf(7.02, 9.99, 10.0, 10.01, 46.3, 60.02, 90.0, 119.99)) repeat(6) { round ->
            val samples = (minutes * minute).toLong() + r.nextInt(320)
            // The only pauses are at one end of what is searched, or anywhere, or nowhere.
            val steps = ((samples + 319) / 320).toInt()
            val l = FloatArray(steps) { -20f + r.nextFloat() }
            if (round < 4) { var i = round * 700; while (i + 20 < steps) { for (k in i until i + 20) l[k] = -60f; i += if (round < 2) 2900 else 300 + r.nextInt(3000) } }
            val cuts = SplitCuts.find(l, samples)
            assertEquals(kotlin.math.ceil(samples / (5.0 * minute)).toInt(), cuts.size + 1)
            val plan = SplitPlan(samples, cuts.map { it.at }, List(cuts.size + 1) { true })
            assertTrue(plan.valid)
            assertEquals(samples, (0 until plan.count).sumOf { plan.end(it) - plan.start(it) })
            for (i in 0 until plan.count) assertTrue("$minutes $round $i", plan.end(i) - plan.start(i) in 5 * minute / 2..6 * minute)
            cuts.forEachIndexed { i, c -> assertTrue(abs(c.at - (i + 1) * samples / plan.count) <= 30 * 16_000 + 320) }
        }
    }

    @Test fun whatCountsAsSound() {
        val steps = 15_000
        fun has(l: FloatArray) = SplitCuts.hasSound(l, 0, l.size)
        val r = Random(3)
        fun noise(db: Float) = FloatArray(steps) { db + r.nextFloat() * 2 - 1 }
        assertFalse("digital silence", has(FloatArray(steps) { SoundLevels.SILENCE }))
        for (db in listOf(-68f, -60f, -50f)) {
            assertFalse("a quiet room at $db", has(noise(db)))
            assertTrue("one word in it", has(noise(db).also { l -> for (i in 500 until 530) l[i] = db + 15f + maxOf(0f, -58f - db - 10f) }))
        }
        assertTrue("a steady loud noise", has(noise(-30f)))
        assertTrue(has(levels(steps)))
        assertFalse("nothing at all", SplitCuts.hasSound(FloatArray(0), 0, 0))
    }

    // ---- the files

    /** 16-bit samples as they are; [short]: the encoder loses some. */
    private fun audio(dir: File, short: Long = 0, seen: MutableList<ShortArray>? = null) = SplitAudio(dir,
        decode = { f, emit -> val b = f.readBytes(); for (i in 0 until b.size / 2) emit(((b[2 * i].toInt() and 0xFF) or (b[2 * i + 1].toInt() shl 8)).toShort()) },
        encode = { f, feed ->
            var got = ShortArray(1 shl 16); var n = 0
            feed { s -> if (n == got.size) got = got.copyOf(n * 2); got[n++] = s }
            seen?.add(got.copyOf(n))
            f.outputStream().buffered().use { OggOpusFile.write(it, (n - short)) }
            n.toLong()
        })

    /** Sound with pauses of 400 ms, different everywhere. */
    private fun recording(seconds: Int, extra: Int = 0): ByteArray {
        val r = Random(5)
        val n = seconds * 16_000 + extra
        val b = ByteArray(n * 2)
        for (i in 0 until n) {
            val loud = i / 320 % 190 < 170
            val v = r.nextInt(if (loud) 16_000 else 100) - (if (loud) 8_000 else 50)
            b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte()
        }
        return b
    }
    private fun source(b: ByteArray) = AudioSource("통화.m4a", "audio/mp4", b.size.toLong(), { b.inputStream() })
    private fun samples(b: ByteArray) = ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xFF) or (b[2 * it + 1].toInt() shl 8)).toShort() }

    @Test fun thePiecesTogetherAreTheRecordingToTheSample() = runBlocking {
        val dir = tmp.newFolder()
        val b = recording(11 * 60, extra = 123)
        val seen = mutableListOf<ShortArray>()
        val plan = audio(dir, seen = seen).plan(7, source(b))
        assertEquals(3, plan.count)
        assertArrayEquals(samples(b), seen.reduce { x, y -> x + y })
        for (c in plan.cuts) assertTrue("in a pause", c / 320 % 190 in 170..189)
        assertEquals(listOf(true, true, true), plan.sound)
        assertEquals("only the pieces are left", setOf("7-0.ogg", "7-1.ogg", "7-2.ogg"), File(dir, SplitAudio.DIR).list()!!.toSet())
        assertEquals(listOf(SplitAudio.DIR), dir.walkTopDown().filter { it.isFile }.map { it.parentFile.name }.distinct().toList())

        // Taken from the cache: the recording is not even opened.
        val closed = AudioSource("x", "audio/mp4", b.size.toLong(), { error("read again") })
        val first = audio(dir).piece(7, plan, 1, listOf(1, 2), closed)
        assertEquals("audio.ogg" to "audio/ogg", first.displayName to first.mimeType)
        val before = first.open().readBytes()

        // Gone or damaged: made again at the same places, and only those that are still needed.
        File(dir, "${SplitAudio.DIR}/7-0.ogg").delete(); File(dir, "${SplitAudio.DIR}/7-1.ogg").delete()
        File(dir, "${SplitAudio.DIR}/7-2.ogg").writeBytes(ByteArray(50))
        seen.clear()
        val again = audio(dir, seen = seen).piece(7, plan, 1, listOf(1, 2), source(b))
        assertEquals(before.size, again.open().readBytes().size)
        assertArrayEquals(samples(b).copyOfRange(plan.start(1).toInt(), plan.samples.toInt()), seen.reduce { x, y -> x + y })
        assertEquals(setOf("7-1.ogg", "7-2.ogg"), File(dir, SplitAudio.DIR).list()!!.toSet())
        assertEquals(setOf(7L), audio(dir).ids())
        File(dir, "${SplitAudio.DIR}/70-0.ogg").writeBytes(ByteArray(1))
        audio(dir).delete(7)
        assertEquals("not those of 70", setOf(70L), audio(dir).ids())

        val other = runCatching { audio(dir).piece(7, plan, 0, listOf(0), source(b.copyOf(b.size - 2))) }.exceptionOrNull()
        assertTrue("$other", other is SplitPieces.ChangedException)
    }

    @Test fun whatGoesWrongLeavesNothingBehind() = runBlocking {
        val b = recording(8 * 60)
        fun SplitAudio.fails() = runCatching { runBlocking { plan(1, source(b)) } }.exceptionOrNull()
        tmp.newFolder().let { d ->
            assertTrue((audio(d, short = 961).fails() as EngineException).messageKo.startsWith(AudioPreparer.BROKEN))
            assertEquals(0, d.walkTopDown().count { it.isFile })
        }
        tmp.newFolder().let { d ->
            assertTrue(SplitAudio(d, { _, _ -> throw CancellationException() }, { _, _ -> 0 }).fails() is CancellationException)
            assertEquals(AudioPreparer.EMPTY, (SplitAudio(d, { _, _ -> }, { _, _ -> 0 }).fails() as EngineException).messageKo)
            assertTrue((SplitAudio(d, { _, _ -> error("codec") }, { _, _ -> 0 }).fails() as EngineException).messageKo.startsWith(AudioPreparer.FAILED))
            assertEquals(0, d.walkTopDown().count { it.isFile })
        }
        assertTrue("the worker has its own words", runCatching { audio(tmp.newFolder()).plan(1, AudioSource("x", "audio/mp4", 1, { throw java.io.FileNotFoundException() })) }.exceptionOrNull() is java.io.FileNotFoundException)
    }

    // ---- the whole way over the wire

    /**
     * A server that knows where each word is said and works out from the length of each Ogg it gets which stretch it holds.
     * It answers like OpenRouter.
     */
    private class Server(val words: List<Pair<String, Long>>, val fail: (Int) -> MockResponse? = { null }) : Dispatcher() {
        val bodies = mutableListOf<String>()
        private var from = 0L
        override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
            val raw = request.body.readByteArray()
            val text = String(raw, Charsets.ISO_8859_1)
            bodies += text.replace(Regex("--[0-9a-f-]{36}"), "--B").substringBefore("OggS")
            fail(bodies.size)?.let { return it }
            val start = text.indexOf("OggS"); val last = text.lastIndexOf("OggS")
            fun long(at: Int) = java.nio.ByteBuffer.wrap(raw, at, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).long
            assertTrue(start >= 0)
            val samples = (long(last + 6) - 312) / 3
            val here = words.filter { it.second in from until from + samples }
            val json = here.joinToString(",") { (w, at) -> """{"word":"$w","start":${(at - from) / 16000.0},"end":${(at - from) / 16000.0 + 0.3},"speaker":1}""" }
            from += samples
            MockResponse().setBody("""{"text":"${here.joinToString(" ") { it.first }}","words":[$json],"usage":{"cost":0.001}}""")
        }
    }

    private suspend fun send(b: ByteArray, durationMs: Long, server: Server, split: Long = MaiSplit.SPLIT_MS): SendRun.Result = MockWebServer().use { web ->
        web.dispatcher = server
        val dir = tmp.newFolder()
        // Whole it is a WAV, which goes as it is; the pieces are made as on the phone.
        val client = MaiTranscribeClient(OkHttpClient(), "k", preparer = AudioPreparer(dir), testBase = web.url("/").toString().trimEnd('/'))
        val env = object : SendRun.Env {
            override fun estimate(audioMs: Long) = 1L
            override suspend fun close(ref: String, audioMs: Long, costMicros: Long, charge: Boolean, done: Boolean) = Unit
            override suspend fun turn(leftMs: Long, say: String?) = Unit
            override suspend fun book(ref: String, audioMs: Long, say: String?) = true
            override suspend fun send(audio: AudioSource, options: io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions, listener: io.github.stopthinkingman.kirok.network.gemini.TranscribeListener, job: String?) = client.transcribe(audio, options, listener)
            override suspend fun submitting() = Unit
            override suspend fun pause(ms: Long) = Unit
            override suspend fun matching() = Unit
        }
        val job = SendRun.Job(MaiProvider.OPENROUTER, AudioSource("통화.wav", "audio/wav", b.size.toLong(), { b.inputStream() }),
            io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions(durationMs, listOf("키록"), diarizeMaxMs = MAI_MAX_MS), "m", "m")
        SendRun(1, job, SendStore(File(dir, "s")), audio(dir), env, splitMs = split).run()
    }

    @Test fun noWordIsLostOrDoubledAtACut() = runBlocking {
        // As a WAV it stays under what one request takes.
        val seconds = 12 * 60
        val b = recording(seconds)
        // Every 0.2 s, and one on each side of every place a cut can be at.
        val words = (0 until seconds * 5).map { "w$it" to it * 3200L + 100 }
        for (fail in listOf(false, true)) {
            val server = Server(words) { n -> if (fail && n == 1) MockResponse().setResponseCode(520) else null }
            val t: Transcript = (send(b, seconds * 1000L, server, split = if (fail) MaiSplit.SPLIT_MS else 10 * 60_000L) as SendRun.Result.Done).transcript
            assertEquals(words.map { it.first }, t.words.map { it.text })
            assertEquals(words.map { it.first }, t.text.split(" "))
            for ((w, x) in t.words.zip(words)) assertTrue("${w.text} ${w.startMs}", abs(w.startMs - x.second / 16) <= 1)
            assertEquals(if (fail) 4 else 3, server.bodies.size)
            for (piece in server.bodies.takeLast(3)) {
                assertTrue(piece, "name=\"diarize\"\r\nContent-Length: 4\r\n\r\ntrue\r\n" in piece)
                assertTrue("name=\"keyterms[]\"" in piece && "filename=\"audio.ogg\"" in piece && "통화" !in piece)
            }
        }
    }

    /** What version 0.11.1 sent on a phone without speaker models, to the byte but for the boundary. */
    @Test fun theFirstRequestIsTheOneOfEarlierVersions() = runBlocking {
        for (minutes in listOf(1, 14, 16, 46, 60)) {
            val server = Server(listOf("하나" to 0L)) { MockResponse().setBody("""{"text":"하나"}""") }
            send("OggSabc".toByteArray(), minutes * 60_000L, server)
            assertEquals(listOf(BODY_0_11_1), server.bodies)
        }
    }

    private companion object {
        fun part(name: String, value: String) = "--B\r\nContent-Disposition: form-data; name=\"$name\"\r\nContent-Length: ${value.toByteArray().size}\r\n\r\n$value\r\n"
        val BODY_0_11_1 = part("model", "microsoft/mai-transcribe-2.5") + part("response_format", "verbose_json") + part("timestamp_granularities[]", "word") +
            part("diarize", "true") + String(part("keyterms[]", "키록").toByteArray(), Charsets.ISO_8859_1) +
            "--B\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\nContent-Length: 7\r\n\r\n"
    }
}

/** A sound Ogg file of a given length without an encoder. */
internal object OggOpusFile {
    fun write(out: java.io.OutputStream, samples: Long) {
        val w = OggOpusWriter(out, 312, 16_000, 7)
        val packet = ByteArray(40) { if (it == 0) 0x48 else it.toByte() }
        repeat(((samples * 3 + 312 + 959) / 960).toInt() + 1) { w.packet(packet) }
        w.finish(samples * 3)
    }
}

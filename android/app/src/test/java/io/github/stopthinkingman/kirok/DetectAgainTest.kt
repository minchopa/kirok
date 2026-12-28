package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.settings.DetectLogText
import io.github.stopthinkingman.kirok.worker.DetectLog
import io.github.stopthinkingman.kirok.worker.RescanBook
import io.github.stopthinkingman.kirok.worker.ScanVia
import io.github.stopthinkingman.kirok.worker.SignalPass
import io.github.stopthinkingman.kirok.worker.SilenceCheck
import io.github.stopthinkingman.kirok.worker.StabilityCheck.Sample
import io.github.stopthinkingman.kirok.worker.StabilityCheck.complete
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

class DetectAgainTest {
    @get:Rule val tmp = TemporaryFolder()

    /** The trigger as WorkManager keeps it: it fires once, and one registered from inside its own run listens after that run. */
    private class Phone {
        val files = mutableListOf<String>()
        val found = linkedSetOf<String>()
        var listening = true
        private var again = false
        private var registered = false
        /** Files that appear at a moment of the run. */
        var whileScanning: String? = null
        var afterListen: String? = null

        fun create(name: String) { files += name; if (listening) { listening = false; run() } }

        private fun run(): Unit = runBlocking {
            SignalPass.run(object : SignalPass.Steps {
                override suspend fun scan() {
                    val list = files.toList()
                    whileScanning?.let { whileScanning = null; create(it) }
                    found += list
                }
                override fun listen() { registered = true; afterListen?.let { afterListen = null; create(it) } }
                override fun lookAgain() { again = true }
            })
            listening = registered.also { registered = false }
            if (again) { again = false; found += files }
        }
    }

    @Test fun `a file that appears while the trigger does not listen is found without the periodic scan`() {
        val during = Phone().apply { whileScanning = "b" }
        during.create("a")
        assertEquals(setOf("a", "b"), during.found)
        val late = Phone().apply { afterListen = "c" }
        late.create("a")
        assertEquals(setOf("a", "c"), late.found)
        late.create("d")
        assertTrue("d" in late.found)
    }

    @Test fun `a scan that fails is followed by another look too`() = runBlocking {
        val calls = mutableListOf<String>()
        SignalPass.run(object : SignalPass.Steps {
            override suspend fun scan() { calls += "scan"; error("simulated") }
            override fun listen() { calls += "listen" }
            override fun lookAgain() { calls += "again" }
        })
        assertEquals(listOf("scan", "listen", "again"), calls)
    }

    // ---- unfinished files

    private val book get() = RescanBook(File(tmp.root, "rescan.json"))

    @Test fun `an unfinished file is looked at again after a minute, five times and no more`() {
        val left = setOf("content://x/홍길동.m4a")
        var now = 1_000_000L
        var extra = 0
        // Ten hours with a scan every minute, each in a new process.
        repeat(600) { if (book.afterScan(left, left, now)) extra++; now += RescanBook.DELAY_MS }
        assertEquals(RescanBook.MAX_TRIES, extra)
        assertFalse("홍길동" in File(tmp.root, "rescan.json").readText())
        // Another file has its own tries, and one that was finished meanwhile starts anew.
        assertTrue(book.afterScan(left + "content://x/2", left + "content://x/2", now))
        now += RescanBook.DELAY_MS
        assertFalse(book.afterScan(emptySet(), left, now))
        assertTrue(book.afterScan(left, left, now + 1))
    }

    @Test fun `scans in between use up no tries`() {
        val left = setOf("u")
        assertTrue(book.afterScan(left, left, 0))
        repeat(20) { assertFalse(book.afterScan(left, left, 1_000L + it)) }
        repeat(4) { assertTrue(book.afterScan(left, left, (it + 1) * RescanBook.DELAY_MS)) }
        assertFalse(book.afterScan(left, left, 5 * RescanBook.DELAY_MS))
    }

    @Test fun `an unreadable file is read at every extra look, then once a day`() {
        val left = setOf("u")
        var now = 0L
        var read = -1L
        var reads = 0
        repeat(60) {
            if (read < 0 || book.readAgain("u", read, now)) { reads++; read = now }
            book.afterScan(left, left, now + 1)
            now += RescanBook.DELAY_MS + 2
        }
        assertEquals(1 + RescanBook.MAX_TRIES, reads)
        assertTrue(book.readAgain("u", read, read + 24 * 3_600_000L))
        assertTrue("left behind by an older version", book.readAgain("other", 0, now))
    }

    @Test fun `a broken book starts anew`() {
        File(tmp.root, "rescan.json").writeText("{")
        assertTrue(book.afterScan(setOf("u"), setOf("u"), 0))
    }

    @Test fun `a file is complete when it stopped growing and the listing knows its size`() {
        val now = 100 * 60_000L
        assertTrue(complete(10, Sample(10, now), Sample(10, now), now))
        assertFalse(complete(10, Sample(10, now), Sample(11, now), now))
        assertFalse(complete(0, Sample(0), Sample(0), now))
        assertFalse("the listing is behind: still being written", complete(4, Sample(10, now), Sample(10, now), now))
        assertTrue("the listing stays behind", complete(4, Sample(10, 0), Sample(10, now - 10 * 60_000), now))
        assertFalse("only the listing is known", complete(10, Sample(10), Sample(12), now))
        assertFalse("gone", complete(10, Sample(10), Sample(-1), now))
    }

    // ---- how it was found

    @Test fun `the way is kept per recording and goes with it`() {
        val log = DetectLog(File(tmp.root, "log"))
        assertTrue(log.recent().isEmpty())
        for (i in 1L..120L) log.put(DetectLog.Entry(i, i * 1000, i * 1000 + 8_000, ScanVia.entries[(i % 4).toInt()]))
        assertEquals((120L downTo 101L).toList(), log.recent().map { it.id })
        assertEquals(DetectLog.KEEP, log.ids().size)
        log.delete(120)
        assertEquals(119L, log.recent().first().id)
        File(tmp.root, "log/119").writeText("broken")
        assertEquals(118L, log.recent().first().id)
        assertEquals("118000 126000 open", File(tmp.root, "log/118").readText()) // two times and the way, nothing else
    }

    @Test fun `the diagnostics say when and how`() {
        val e = DetectLog.Entry(1, 0, 65_000, ScanVia.RECHECK)
        assertEquals("재확인 · 1분 5초 뒤", DetectLogText.title(e))
        assertEquals("생긴 시각 1월 1일 00:00:00\n잡힌 시각 1월 1일 00:01:05", DetectLogText.times(e, ZoneOffset.UTC))
        assertEquals("0초 뒤", DetectLogText.delay(-5_000))
        assertEquals("2시간 3분 뒤", DetectLogText.delay(2 * 3_600_000L + 3 * 60_000 + 59_000))
    }

    // ---- silence

    /** A tone whose level (RMS) is [db] dBFS. */
    private fun tone(db: Double, ms: Int, offset: Float = 0f) = FloatArray(16 * ms) {
        (10.0.pow(db / 20) * Math.sqrt(2.0) * sin(2 * PI * 200 * it / 16_000)).toFloat() + offset
    }

    private fun silent(vararg parts: FloatArray, durationMs: Long = parts.sumOf { it.size } / 16L): Boolean? =
        SilenceCheck.Meter().run { parts.forEach(::add); silent(durationMs) }

    @Test fun `only what stays under the limit all the time is silent`() {
        assertEquals(true, silent(FloatArray(48_000)))
        assertEquals(true, silent(tone(-71.0, 3_000)))
        assertEquals(false, silent(tone(-69.0, 3_000)))
        assertEquals("one soft syllable", false, silent(FloatArray(40_000), tone(-60.0, 90), FloatArray(6_560)))
        assertEquals("at the very end", false, silent(FloatArray(48_000), tone(-60.0, 20)))
        assertEquals("a constant offset is not a sound", true, silent(tone(-80.0, 3_000, offset = 0.1f)))
    }

    @Test fun `what was not heard as a whole is not called silent`() {
        assertEquals(null, silent(FloatArray(16_000), durationMs = 3_000))
        assertEquals(null, silent(FloatArray(0), durationMs = 0))
        assertEquals(null, silent(FloatArray(48_000) { Float.NaN }))
    }

}

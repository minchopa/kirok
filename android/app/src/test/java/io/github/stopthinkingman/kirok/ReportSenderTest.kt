package io.github.stopthinkingman.kirok

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.report.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** What leaves the phone, when, and what a relay that is broken in any way does to the app: nothing. */
class ReportSenderTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private var now = ReportSamples.NOW
    private var allowed = true
    private var wifi = true
    private lateinit var dir: File
    private lateinit var reports: Reports

    @Before fun start() { server.start(); dir = File(tmp.root, "reports"); reports = ReportSamples.reports(dir) { now }.also { it.turnOn() } }
    @After fun stop() { runCatching { server.shutdown() } }

    private fun sender(http: OkHttpClient = ReportSender.client(), url: String = server.url("/v1/report").toString()) =
        ReportSender(url, "Kirok/0.0.0", reports, { allowed }, SendGate { wifi }, http)

    /** Another one for every [n]: spelled out, as numbers do not count in the fingerprint. */
    private fun bug(n: Int) = "$n".map { 'a' + (it - '0') }.joinToString("").let { name ->
        IllegalStateException("x").apply { stackTrace = arrayOf(StackTraceElement("io.github.stopthinkingman.kirok.Made_$name", "up", null, n)) }
    }
    private fun happen(n: Int) = reports.error(ReportDomain.TRANSCRIBE_ONDEVICE, ReportCode.ENGINE_FAILED, null, bug(n), null)
    private fun answer(code: Int) = server.enqueue(MockResponse().setResponseCode(code))
    private fun pass(s: ReportSender = sender()) = runBlocking { s.pass() }
    private val hour = 60 * 60 * 1000L

    @Test fun exactlyWhatTheScreenShows() {
        happen(1); happen(1); happen(2)
        val shown = reports.waiting().map(Report::encode)
        answer(202); answer(202)
        assertNull(pass())
        assertEquals(2, server.requestCount)
        for (text in shown) server.takeRequest().let { r ->
            assertEquals(text, r.body.readUtf8()); assertEquals("POST", r.method); assertEquals("/v1/report", r.path)
            assertEquals("application/json", r.getHeader("Content-Type"))
            // Nothing else about the phone or the user in the headers.
            assertEquals(setOf("content-type", "content-length", "host", "connection", "accept-encoding", "user-agent"), r.headers.names().map { it.lowercase() }.toSet())
            assertEquals("Kirok/0.0.0", r.getHeader("User-Agent"))
        }
        assertEquals(emptyList<Report>(), reports.waiting())
    }

    /** Taken, and refused for good: neither is sent again. */
    @Test fun whatIsSettled() {
        for (code in listOf(200, 202, 204, 400, 413, 422)) { happen(code); answer(code); pass(); now += 25 * hour; assertTrue("$code", reports.waiting().isEmpty()) }
        assertEquals(6, server.requestCount)
        assertNull(pass()); assertEquals(6, server.requestCount)
    }

    /** One hour, six, a day; what then fails again is dropped. */
    @Test fun threeMoreTimesAndThenGone() {
        happen(1)
        for ((i, wait) in listOf(hour, 6 * hour, 24 * hour).withIndex()) {
            answer(listOf(500, 429, 404)[i])
            assertEquals(ReportSender.Next(wait), pass())
            now += wait - 1000; pass()
            assertEquals("not a moment sooner", i + 1, server.requestCount)
            now += 1000
        }
        answer(503)
        assertNull(pass())
        assertEquals(4, server.requestCount); assertTrue(reports.waiting().isEmpty())
        now += 48 * hour; assertNull(pass()); assertEquals(4, server.requestCount)
    }

    /** What the relay did not take now, the next would meet too. */
    @Test fun aFailureEndsTheRound() {
        happen(1); happen(2); answer(500)
        assertEquals(hour, pass()!!.delayMs)
        assertEquals(1, server.requestCount); assertEquals(2, reports.waiting().size)
        answer(202); now += ReportSender.PAUSE_MS
        pass(); assertEquals("the other one", 1, reports.waiting().size)
    }

    @Test fun theSameErrorOnceADay() {
        happen(1); answer(202); pass()
        val first = ReportScrub.check(server.takeRequest().body.readUtf8())!!
        happen(1); happen(1)
        assertTrue(pass()!!.delayMs > 23 * hour); assertEquals(1, server.requestCount)
        now += 24 * hour; answer(202); assertNull(pass())
        val second = ReportScrub.check(server.takeRequest().body.readUtf8())!!
        assertEquals(2, second.count); assertNotEquals(first.reportId, second.reportId)
    }

    /** Counted while the request was on its way: neither lost nor counted twice. */
    @Test fun oneMoreWhileItIsSent() {
        happen(1)
        val sent = reports.next()!!
        happen(1); happen(1)
        reports.done(sent)
        val rest = reports.waiting().single()
        assertEquals(1, sent.count); assertEquals(2, rest.count); assertNotEquals(sent.reportId, rest.reportId)
        // Deleted and new since: the answer to the old one says nothing about it.
        val old = reports.also { now += 24 * hour }.next()!!
        reports.clear(); happen(1)
        reports.done(old)
        assertEquals(1, reports.waiting().size)
    }

    @Test fun noMoreThanTheRelayTakes() {
        for (n in 1..5) happen(n)
        now += 24 * hour; for (n in 6..8) happen(n)
        repeat(8) { answer(202) }
        assertEquals(ReportSender.Next(ReportSender.PAUSE_MS), pass()); assertEquals(5, server.requestCount)
        assertNull(pass()); assertEquals(8, server.requestCount)
    }

    /** 410: until the next version, not until the next start. */
    @Test fun theOffSwitch() {
        happen(1); happen(2); answer(410)
        assertNull(pass()); assertTrue(reports.waiting().isEmpty())
        happen(3)
        assertNull(pass()); assertEquals(1, server.requestCount)
        val again = ReportSamples.reports(dir) { now }; again.start()
        assertNull(again.next()); assertNull(again.waitMs())
        val newer = ReportSamples.reports(dir, ReportSamples.run.copy(versionCode = ReportSamples.VERSION + 1)) { now }; newer.start()
        assertTrue(newer.next() != null)
    }

    // ---- G1

    @Test fun withoutConsentNothingIsSent() = runBlocking {
        for (n in 1..3) happen(n)
        allowed = false
        assertNull(pass()); assertEquals(0, server.requestCount)
        // Asked before each one: turned off after the first.
        allowed = true; answer(202)
        var asked = 0
        assertNull(ReportSender(server.url("/").toString(), "k", reports, { ++asked == 1 }, SendGate.OPEN).pass())
        assertEquals(1, server.requestCount)
        reports.turnOff()
        assertNull(pass()); assertEquals(1, server.requestCount); assertTrue(reports.erase()); assertFalse(dir.exists())
    }

    @Test fun offWhileARequestIsOut() = runBlocking {
        happen(1)
        val out = reports.next()!!
        reports.turnOff(); reports.erase(); reports.done(out); reports.failed(out); reports.stop()
        assertFalse("no file comes back", dir.exists())
        reports.turnOn(); assertTrue(reports.waiting().isEmpty())
        // On again before the relay answers: whatever it says belongs to the consent before.
        for (code in listOf(202, 410, 500)) {
            happen(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse { reports.turnOff(); reports.turnOn(); happen(1); return MockResponse().setResponseCode(code) }
            }
            pass()
            assertEquals("$code: still waits, and may go", 0L, reports.waitMs()); assertEquals("$code", 1, reports.waiting().size)
            reports.turnOff(); reports.turnOn()
        }
    }

    /** Turned off after the consent was asked for: before the request (1), and when the connection to the relay stands (2). */
    @Test fun offRightBeforeItIsSent() = runBlocking {
        for (moment in 1..2) for (again in listOf(false, true)) {
            reports.turnOn(); happen(1); happen(2)
            var asked = 0
            val gate = SendGate { if (++asked == moment) { reports.turnOff(); if (again) reports.turnOn() }; true }
            assertNull("$moment $again", ReportSender(server.url("/").toString(), "k", reports, { true }, gate).pass())
            assertEquals("the case of this test", moment, asked)
            assertEquals("$moment $again", 0, server.requestCount)
            reports.turnOff()
        }
    }

    @Test fun theConsentAndTheScheduledWork() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }, PlainCipher()) {}
        try {
            reports.turnOff(); reports.erase()
            var cancelled = 0
            // Without an address there is nothing to agree to.
            val nowhere = ReportConsent(settings, reports, offered = false, cancelSending = { cancelled++ }) { now }
            nowhere.enable(); assertFalse(settings.current().errorReportEnabled || reports.enabled || dir.exists())
            val consent = ReportConsent(settings, reports, cancelSending = { cancelled++ }) { now }
            consent.enable(); happen(1); assertEquals(0, cancelled)
            consent.disable()
            assertEquals(1, cancelled); assertFalse(dir.exists()); assertNull(consent.reconcile())
            consent.enable(); assertTrue("off and on again: an empty queue", reports.waiting().isEmpty())
            // A build that lost its address, or the main consent withdrawn: found at the start.
            assertNull(nowhere.reconcile())
            assertEquals(2, cancelled); assertFalse(dir.exists() || settings.current().errorReportEnabled)
            // Every way asks the settings, not what this process remembers.
            consent.enable(); happen(1); settings.turnErrorReportsOff(); answer(202)
            assertNull(ReportSender(server.url("/").toString(), "k", reports, { consent.reconcile() != null }, SendGate.OPEN).pass())
            assertEquals(0, server.requestCount); assertFalse(dir.exists())
            // The scheduled work cannot be cancelled: all else is done, and the work finds nothing.
            val stuck = ReportConsent(settings, reports, cancelSending = { throw IllegalStateException("x") }) { now }
            stuck.enable(); happen(1); stuck.disable()
            assertFalse(dir.exists() || settings.current().errorReportEnabled || reports.enabled)
            assertNull(ReportSender(server.url("/").toString(), "k", reports, { stuck.reconcile() != null }, SendGate.OPEN).pass())
            assertEquals(0, server.requestCount)
        } finally { scope.cancel() }
    }

    @Test fun oneWakeUpForEachThatWaits() {
        var woken = 0
        reports.onError = { woken++ }
        happen(1); assertEquals(1, woken)
        reports.error(ReportDomain.TRANSCRIBE_MAI, ReportCode.OFFLINE, null, bug(1), null); assertEquals("not reported", 1, woken)
        reports.turnOff(); happen(2); assertEquals(1, woken)
    }

    // ---- G6

    @Test fun onlyOnWifi() {
        happen(1); wifi = false
        val wait = pass()!!
        assertTrue(wait.forWifi); assertEquals(0, server.requestCount)
        repeat(5) { pass() }
        assertEquals("no try is counted", listOf<String>(), File(dir, "sending").let { if (it.exists()) it.readLines().filter(String::isNotEmpty) else emptyList() })
        wifi = true; answer(202)
        assertNull(pass()); assertEquals(1, server.requestCount); assertTrue(reports.waiting().isEmpty())
        assertNull(pass()); assertEquals("once", 1, server.requestCount)
    }

    // ---- G5

    /** Silence is cut short, a redirect is not followed, and no cookie comes back. */
    @Test fun aRelayThatIsBroken() {
        val quick = ReportSender.client().newBuilder().readTimeout(300, TimeUnit.MILLISECONDS).callTimeout(300, TimeUnit.MILLISECONDS).build()
        ReportSender.client().let { c ->
            assertEquals(listOf(10_000, 20_000, 20_000), listOf(c.connectTimeoutMillis, c.readTimeoutMillis, c.callTimeoutMillis))
            assertFalse(c.followRedirects || c.followSslRedirects || c.retryOnConnectionFailure)
        }
        val other = MockWebServer().apply { start() }
        val broken = listOf(
            MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE), MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START),
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST), MockResponse().setResponseCode(500).setBody("{".repeat(100_000)),
            MockResponse().setResponseCode(308).setHeader("Location", other.url("/").toString()), MockResponse().setStatus("HTTP/1.1 999 ???"),
        )
        for ((i, b) in broken.withIndex()) {
            if (i % 5 == 0) now += 24 * hour
            reports.clear(); happen(100 + i); server.enqueue(b.addHeader("Set-Cookie", "a=b"))
            assertEquals("$i", ReportSender.Next(hour), pass(sender(quick)))
            assertEquals("$i", 1, reports.waiting().size)
        }
        assertEquals(0, other.requestCount); other.shutdown()
        val port = server.port; server.shutdown()
        reports.clear(); now += 24 * hour; happen(200)
        assertEquals(ReportSender.Next(hour), pass(sender(url = "http://127.0.0.1:$port/")))
    }

    /** The transcription goes its way as if there were no reports: same result, same words, same requests. */
    @Test fun aTranscriptionDoesNotNotice() {
        fun run(name: String, with: (() -> Unit)?): List<Any?> {
            val out = ArrayList<Any?>()
            for (first in listOf(SendWorld.Reply.Ok(), SendWorld.Reply.Code(520), SendWorld.Reply.Unreadable)) {
                val w = SendWorld(tmp.newFolder("$name${out.size}"), 5 * 60_000L).apply { replies += listOf(first, first) }
                runBlocking { w.drive() }
                w.finals.forEach { e -> ErrorReporter.report(ReportDomain.TRANSCRIBE_MAI, e.reportCode, e.code, e) }
                with?.invoke()
                out.addAll(listOf(w.state, w.reason, w.transcript?.text, w.sent.size, w.booked.size))
            }
            return out
        }
        val plain = run("off", null)
        val quick = ReportSender.client().newBuilder().readTimeout(300, TimeUnit.MILLISECONDS).callTimeout(300, TimeUnit.MILLISECONDS).build()
        val bad = listOf(
            "refused" to null, "silent" to MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE), "500" to MockResponse().setResponseCode(500),
            "half" to MockResponse().setBody("half an answer").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY), "410" to MockResponse().setResponseCode(410),
        )
        for ((name, answer) in bad) {
            reports.turnOff(); reports.turnOn()
            val before = server.requestCount
            val s = if (answer == null) sender(quick, "http://127.0.0.1:1/") else sender(quick)
            assertEquals(name, plain, ReportSamples.installed(reports) { run(name) { answer?.let { server.enqueue(it.clone()) }; pass(s) } })
            if (answer != null) assertTrue(name, server.requestCount > before)
            assertTrue("$name: only the relay's own files", dir.listFiles().orEmpty().all { it.isFile && it.length() < Report.MAX_BYTES })
        }
        // The directory is gone, or a file: still nothing to be seen.
        dir.deleteRecursively(); dir.writeText("x")
        assertEquals(plain, ReportSamples.installed(reports) { run("nodir", null) })
    }

    /** The real client of the engine and the relay in one process share nothing. */
    @Test fun theEnginesClientIsAnother() {
        val engine = OkHttpClient()
        val mine = ReportSender.client()
        assertTrue(engine.dispatcher !== mine.dispatcher && engine.connectionPool !== mine.connectionPool)
        val c = MaiTranscribeClient(engine, "tok-123", MaiProvider.OPENROUTER, "", AudioPreparer(tmp.root), server.url("/").toString().trimEnd('/'))
        server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
        val e = runBlocking { runCatching { c.transcribe(AudioSource("a.mp3", "audio/mpeg", 3) { "abc".byteInputStream() }, TranscriptionOptions(5000), Submission()) }.exceptionOrNull() }
        assertTrue("$e", e is EngineException)
        reports.error(ReportDomain.TRANSCRIBE_MAI, (e as EngineException).reportCode, e.code, e, null); server.takeRequest()
        answer(202); pass()
        val sent = server.takeRequest()
        assertNull(sent.getHeader("Authorization")); assertFalse("tok-123" in sent.body.readUtf8())
    }
}

package io.github.stopthinkingman.kirok

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.report.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** G1 (nothing is kept while reports are off) and the rules of the files. */
class ReportsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var dir: File
    private lateinit var settings: SettingsRepository
    private var now = ReportSamples.NOW

    @Before fun open() {
        dir = File(tmp.root, "no_backup/reports")
        settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }, PlainCipher()) {}
    }

    @After fun close() = scope.cancel()

    private fun reports(run: ProcessRun = ReportSamples.run) = ReportSamples.reports(dir, run) { now }
    private fun files() = dir.walkTopDown().filter { it.isFile }.map { it.name }.toList()
    private fun queued() = files().filter { it.startsWith("q-") }
    private fun bug(n: Int) = IllegalStateException("x").apply { stackTrace = arrayOf(StackTraceElement("io.github.stopthinkingman.kirok.Made$n", "up", null, n)) }

    /** Every way in, with everything that would be reported. */
    private fun everything(r: Reports) = ReportSamples.installed(r) {
        for (d in ReportDomain.entries) for (c in ReportCode.entries) ErrorReporter.report(d, c, 500, bug(1), ReportModel.CUSTOM)
        for (i in 1..Reports.REPEATS + 1) ErrorReporter.reportRepeated(ErrorReporter.Repeating.SUMMARY, 7, ReportDomain.SUMMARY, ReportCode.TIMEOUT, null, bug(2))
        ErrorReporter.settled(ErrorReporter.Repeating.RECORDING, 7)
        ErrorReporter.during(ReportStage.DIARIZE) { }
        CrashCatcher(r, null).uncaughtException(Thread.currentThread(), bug(3))
        end(PreviousRun(ReportSamples.run, null, ReportStage.DIARIZE), 5)?.let(r::exit)
    }

    private fun end(previous: PreviousRun?, reason: Int, pid: Int = 4321, at: Long = ReportSamples.NOW - 1000, version: Int = ReportSamples.VERSION, consent: Long = 1) =
        ExitInfoReader { asked -> ExitRecord(pid, reason, 11, at).takeIf { asked == previous?.run?.pid } }.read(previous, version, consent)

    @Test fun offKeepsNothing() {
        val off = reports()
        assertNull(off.start())
        everything(off)
        assertFalse(dir.exists())
        // The same calls do write once it is on, or the line above would prove nothing.
        off.turnOn(); everything(off)
        assertEquals("${files()}", ReportQueue.MAX_NEW_PER_DAY, queued().size)
    }

    /** While off nobody even looks at the exception; turned off while one is being looked at, nothing of it is written. */
    @Test fun offIsLookedAtBeforeAndAfter() {
        val r = reports(); r.turnOn()
        var looked = 0
        val bug = object : IllegalStateException("x") {
            override fun getStackTrace(): Array<StackTraceElement> { looked++; r.turnOff(); return super.getStackTrace() }
        }
        r.error(ReportDomain.DIARIZE, ReportCode.FAILED, null, bug, null)
        assertTrue(looked > 0)
        assertEquals("turned off meanwhile", emptyList<String>(), queued())
        looked = 0
        r.error(ReportDomain.DIARIZE, ReportCode.FAILED, null, bug, null)
        assertEquals("off", 0, looked)
    }

    @Test fun aMarkerWithoutConsentGoesWithEverything() = runBlocking {
        dir.mkdirs(); File(dir, "enabled").createNewFile()
        val r = reports()
        r.start()
        assertTrue(r.enabled)
        everything(r)
        assertTrue(queued().isNotEmpty())
        assertNull(ReportConsent(settings, r) { now }.reconcile())
        assertFalse(r.enabled)
        assertFalse(dir.exists())
        everything(r)
        assertFalse(dir.exists())
    }

    @Test fun onThenOff() = runBlocking {
        val r = reports(); val consent = ReportConsent(settings, r) { now }
        consent.enable()
        assertTrue(settings.current().errorReportEnabled)
        assertEquals(now, settings.current().errorReportConsentAtMs)
        everything(r)
        assertTrue(files().containsAll(listOf("enabled", "proc", "stage", "caught", "repeats", "day")))
        assertEquals(now, consent.reconcile())
        assertTrue(queued().isNotEmpty())
        consent.disable()
        assertFalse(dir.exists())
        assertFalse(settings.current().errorReportEnabled)
        everything(r)
        assertFalse(dir.exists())
    }

    @Test fun withdrawingTheMainConsentTurnsReportsOff() = runBlocking {
        val r = reports(); val consent = ReportConsent(settings, r) { now }
        settings.onConsentWithdrawn = { save -> consent.disable(save) }
        settings.setConsent(true)
        consent.enable(); everything(r)
        settings.setConsent(true)
        assertTrue("agreeing again changes nothing", settings.current().errorReportEnabled && queued().isNotEmpty())
        settings.setConsent(false)
        assertFalse(settings.current().errorReportEnabled)
        assertFalse(dir.exists())
    }

    @Test fun consentToAnOlderTextIsNone() = runBlocking {
        val r = reports()
        settings.turnErrorReportsOn(now, ReportConsent.VERSION - 1)
        r.turnOn()
        assertNull(ReportConsent(settings, r) { now }.reconcile())
        assertFalse(settings.current().errorReportEnabled)
        assertFalse(dir.exists())
    }

    @Test fun theSettingsAloneTurnNothingOn() = runBlocking {
        settings.turnErrorReportsOn(now, ReportConsent.VERSION)
        val r = reports()
        r.start(); assertFalse(r.enabled)
        assertNull(ReportConsent(settings, r) { now }.reconcile())
        assertFalse(r.enabled || r.hasMarker() || settings.current().errorReportEnabled)
        assertFalse(dir.exists())
    }

    @Test fun whereTheFeatureIsMissingItCannotBeTurnedOn() = runBlocking {
        ReportConsent(settings, null).enable()
        assertFalse(settings.current().errorReportEnabled)
    }

    /** G7: a backup of a phone that sends reports does not turn them on elsewhere. */
    @Test fun aRestoreLeavesReportsOff() = runBlocking {
        val r = reports()
        ReportConsent(settings, r) { now }.enable()
        settings.setWifiOnly(true)
        val exported = settings.exportRestorable()
        assertTrue(exported.keys.none { "error_report" in it })
        val other = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "o.preferences_pb") }, PlainCipher()) {}
        other.applyRestored(exported) { null }
        assertTrue("the restore did something", other.current().wifiOnly)
        assertFalse(other.current().errorReportEnabled)
        // Even a backup made by hand.
        other.applyRestored(exported + ("error_report_enabled" to exported.getValue("v31_wifi_only"))) { null }
        assertFalse(other.current().errorReportEnabled)
    }

    // ---- the queue

    @Test fun theSameErrorIsCounted() {
        val r = reports(); r.turnOn()
        repeat(3) { r.error(ReportDomain.DIARIZE, ReportCode.FAILED, null, bug(1), null) }
        assertEquals(listOf(3), r.waiting().map { it.count })
        r.error(ReportDomain.VOICE, ReportCode.EMBED, null, bug(1), null)
        assertEquals(2, queued().size)
    }

    @Test fun fiveNewOnesADayTwentyInAllFourteenDays() {
        val r = reports(); r.turnOn()
        fun day(d: Int) { now = ReportSamples.NOW + d * ReportQueue.DAY_MS; for (i in 1..9) r.error(ReportDomain.TRANSCRIBE_GEMINI, ReportCode.HTTP_5XX, 500 + (d * 10 + i) % 99, bug(1), null) }
        day(0); assertEquals(5, queued().size)
        for (d in 1..5) day(d)
        assertEquals(20, queued().size)
        assertTrue("the oldest went", queued().none { it.contains("-${ReportSamples.NOW}-") })
        day(5 + 15)
        assertEquals("only today's", 5, queued().size)
    }

    @Test fun whatDoesNotFitTheSchemaIsNotStored() {
        dir.mkdirs()
        val q = ReportQueue(dir)
        val bad = ReportSamples.builder().crash(bug(1)).copy(exceptions = listOf(ClassName("java." + "1".repeat(7))))
        assertFalse(q.add(bad, now))
        assertEquals(emptyList<String>(), queued())
        assertTrue(q.add(ReportSamples.builder().crash(bug(1)), now))
    }

    @Test fun endlessRetriesAreReportedOnce() {
        val r = reports(); r.turnOn()
        fun fail(code: ReportCode = ReportCode.TIMEOUT) = r.repeated("SUMMARY9", ReportDomain.SUMMARY, code, null, bug(1))
        repeat(4) { fail() }
        repeat(9) { fail(ReportCode.OFFLINE) }
        assertEquals("four, and a PC that is off does not count", 0, queued().size)
        fail(); assertEquals(1, r.waiting().single().count)
        repeat(20) { fail() }; assertEquals(1, r.waiting().single().count)
        r.settled("SUMMARY9")
        repeat(4) { fail() }; assertEquals(1, r.waiting().single().count)
        fail(); assertEquals(2, r.waiting().single().count)
        assertTrue("the number of the summary stays in its own file", queued().none { "SUMMARY9" in File(dir, it).readText() })
    }

    // ---- crashes and ends

    @Test fun theOldHandlerIsAlwaysCalled() {
        var called = 0
        val next = Thread.UncaughtExceptionHandler { _, _ -> called++ }
        val r = reports(); r.turnOn()
        CrashCatcher(r, next).uncaughtException(Thread.currentThread(), bug(1))
        assertEquals(1, called); assertEquals(ReportKind.CRASH, r.waiting().single().kind)
        // The directory is gone and cannot be made: writing fails.
        dir.deleteRecursively(); dir.writeText("a file")
        CrashCatcher(r, next).uncaughtException(Thread.currentThread(), bug(2))
        assertEquals(2, called)
        // Even an exception that throws when it is looked at.
        dir.delete(); r.turnOn()
        CrashCatcher(r, next).uncaughtException(Thread.currentThread(), object : RuntimeException() { override val cause: Throwable? get() = throw StackOverflowError() })
        assertEquals(3, called)
    }

    @Test fun theReportersOwnFailuresAreNotReported() {
        val r = reports(); r.turnOn()
        val own = IllegalStateException().apply { stackTrace = arrayOf(StackTraceElement("io.github.stopthinkingman.kirok.report.ReportQueue", "add", null, 1)) }
        r.error(ReportDomain.DB, ReportCode.OTHER, null, own, null)
        CrashCatcher(r, null).uncaughtException(Thread.currentThread(), own)
        assertEquals(0, queued().size)
        assertEquals("still a crash of Java", "4321", File(dir, "caught").readText())
    }

    @Test fun aNewRunTakesOverWhatTheLastLeft() {
        val a = reports(); a.turnOn()
        a.begin(ReportStage.ONDEVICE_STT); a.begin(ReportStage.DIARIZE)
        val b = reports(ProcessRun(99, now, ReportSamples.VERSION))
        assertEquals(PreviousRun(ReportSamples.run, null, ReportStage.DIARIZE), b.start())
        CrashCatcher(b, null).uncaughtException(Thread.currentThread(), bug(1))
        assertEquals(PreviousRun(ProcessRun(99, now, ReportSamples.VERSION), 99, ReportStage.IDLE), reports(ProcessRun(100, now, ReportSamples.VERSION)).start())
    }

    @Test fun stagesNest() {
        val r = reports(); r.turnOn()
        fun stage() = ReportStage.entries[File(dir, "stage").readBytes().single().toInt()]
        val outer = r.begin(ReportStage.ONDEVICE_STT); val inner = r.begin(ReportStage.VOICE_EMBED)
        assertEquals(ReportStage.VOICE_EMBED, stage())
        outer(); assertEquals(ReportStage.VOICE_EMBED, stage())
        inner(); assertEquals(ReportStage.IDLE, stage())
    }

    @Test fun howAProcessEnded() {
        val p = PreviousRun(ReportSamples.run, null, ReportStage.VOICE_EMBED)
        assertEquals(ProcessEnd(false, ReportStage.VOICE_EMBED, 5, 11, now - 1000), end(p, 5))
        assertNotNull("native, though recorded as a crash of Java", end(p, 4))
        assertNotNull(end(p.copy(caughtPid = 1), 4))
        assertNull("the crash handler ran", end(p.copy(caughtPid = 4321), 4))
        assertEquals(true, end(p, 6)?.anr)
        for (r in (0..20) - setOf(4, 5, 6)) assertNull("$r", end(p, r))
        assertNull("no run signed in", end(null, 5))
        assertNull("another version", end(p, 5, version = ReportSamples.VERSION + 1))
        assertNull("another process", end(p, 5, pid = 1))
        assertNull("before that run began", end(p, 5, at = ReportSamples.run.startMs))
        assertNull("before the consent", end(p, 5, consent = now))
        val r = ReportSamples.builder().exit(end(p, 5)!!)
        assertEquals(ReportExit(5, 11), r.exit); assertEquals(ReportStage.VOICE_EMBED, r.stage)
        assertNotNull(ReportScrub.check(Report.encode(r)))
    }
}

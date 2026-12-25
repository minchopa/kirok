package io.github.stopthinkingman.kirok

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.report.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor

/** Once turned off, reports stay off, whatever fails or is cut off on the way: each case goes on to the next start of the app. */
class ReportOffTest {
    @get:Rule(order = 0) val tmp = TemporaryFolder()
    /** What waits for something that never comes fails. All of them together take a few seconds. */
    @get:Rule(order = 1) val limit: Timeout = Timeout.seconds(60)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pid = 4000
    private val now = ReportSamples.NOW

    @After fun close() {
        tmp.root.walkTopDown().forEach { if (it.isDirectory) it.setWritable(true) }
        scope.cancel()
    }

    /** The settings, with what can happen to them. */
    private class Store(private val real: DataStore<Preferences>) : DataStore<Preferences> {
        var beforeSave: suspend () -> Unit = {}
        var afterSave: suspend () -> Unit = {}
        var beforeRead: suspend () -> Unit = {}
        override val data = flow { beforeRead(); emitAll(real.data) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            beforeSave()
            return real.updateData(transform).also { afterSave() }
        }
    }

    /** One run of the app on the files in [root]. */
    private inner class Run(val root: File) {
        val dir = File(root, "reports")
        val store = Store(PreferenceDataStoreFactory.create(scope = scope) { File(root, "s.preferences_pb") })
        val settings = SettingsRepository(store, PlainCipher()) {}
        val reports = ReportSamples.reports(dir, ProcessRun(++pid, now - 60_000, ReportSamples.VERSION)) { now }
        val consent = ReportConsent(settings, reports) { now }
        init { settings.onConsentWithdrawn = { save -> consent.disable(save) } }

        fun queued() = dir.list().orEmpty().filter { it.startsWith("q-") }.sorted()
        fun marked() = File(dir, "enabled").exists()
        fun fail(n: Int) = ReportSamples.installed(reports) {
            ErrorReporter.report(ReportDomain.DIARIZE, ReportCode.FAILED, throwable = bug(n))
            CrashCatcher(reports, null).uncaughtException(Thread.currentThread(), bug(n + 100))
        }

        /** The process ends here: what is on the disk at this moment is all the next one has. */
        fun ends(): File = tmp.newFolder().also { to -> root.copyRecursively(to, overwrite = true) }
    }

    private fun bug(n: Int) = IllegalStateException("x").apply { stackTrace = arrayOf(StackTraceElement("io.github.stopthinkingman.kirok.Made$n", "up", null, n)) }

    private suspend fun on(): Run = Run(tmp.newFolder()).apply { consent.enable(); fail(1); assertEquals("reports are on", 2, queued().size) }

    /** Off from the first line on, nothing new kept, and everything old gone once the settings were read. Twice, to be sure. */
    private suspend fun staysOff(what: String, root: File): Run {
        lateinit var last: Run
        var at = root
        repeat(2) { n ->
            val r = Run(at); val before = r.queued()
            assertNull("$what: start ${n + 1}", r.reports.start())
            assertFalse("$what: on after the start", r.reports.enabled)
            r.fail(2)
            assertEquals("$what: kept before the settings were read", before, r.queued())
            assertNull("$what: turned on again", r.consent.reconcile())
            r.fail(3)
            assertFalse("$what: on", r.reports.enabled || r.settings.current().errorReportEnabled)
            assertEquals("$what: waits to be sent", emptyList<Report>(), r.reports.waiting())
            assertFalse("$what: files left ${r.dir.list()?.toList()}", r.dir.exists())
            last = r; at = r.ends()
        }
        return last
    }

    @Test fun theSettingsCannotBeSaved() = runBlocking {
        val r = on()
        r.store.beforeSave = { throw IOException("x") }
        assertTrue("whoever asked is told", runCatching { r.consent.disable() }.exceptionOrNull() is IOException)
        r.fail(4)
        assertFalse(r.reports.enabled)
        assertFalse(r.dir.exists())
        staysOff("not saved", r.ends())
        Unit
    }

    @Test fun theEndComesWhileTurningOff() = runBlocking {
        val r = on(); val ends = ArrayList<File>()
        r.store.beforeSave = { ends += r.ends() }
        r.store.afterSave = { ends += r.ends() }
        r.consent.disable()
        assertEquals(2, ends.size)
        staysOff("before the settings were saved", ends[0])
        staysOff("after the settings were saved", ends[1])
        Unit
    }

    @Test fun theEndComesDuringTheWithdrawal() = runBlocking {
        val r = on(); val ends = ArrayList<File>()
        r.store.beforeSave = { ends += r.ends() }
        r.store.afterSave = { ends += r.ends() }
        r.settings.setConsent(false)
        assertFalse(r.settings.current().consentGiven)
        staysOff("before the settings were saved", ends.first())
        staysOff("after the settings were saved", ends[1])
        Unit
    }

    /** The screen is left while its button is still at work: that takes nothing back. */
    @Test fun theWithdrawalIsNotCancelled() = runBlocking {
        val r = on(); val saving = CompletableDeferred<Unit>(); val goOn = CompletableDeferred<Unit>()
        r.settings.setConsent(true)
        r.store.beforeSave = { saving.complete(Unit); goOn.await() }
        val screen = launch(Dispatchers.IO) { r.settings.setConsent(false) }
        val cutOff = try {
            saving.await()
            screen.cancel()
            assertFalse("before anything is saved", r.reports.enabled || r.marked())
            r.fail(4)
            assertEquals("nothing to send", emptyList<Report>(), r.reports.waiting())
            r.ends()
        } finally {
            goOn.complete(Unit) // Nothing else ends the save: without it a failure above would wait for ever.
        }
        screen.join()
        assertFalse(r.settings.current().consentGiven || r.settings.current().errorReportEnabled)
        assertFalse(r.dir.exists())
        staysOff("the end came then", cutOff)
        staysOff("afterwards", r.ends())
        Unit
    }

    /** The other consent does not hang on the reports: it is withdrawn, or whoever asked is told. */
    @Test fun aWithdrawalThatCannotBeSaved() = runBlocking {
        val r = on()
        r.store.beforeSave = { throw IOException("x") }
        assertTrue(runCatching { r.settings.setConsent(false) }.exceptionOrNull() is IOException)
        assertFalse(r.reports.enabled)
        staysOff("not saved", r.ends())
        Unit
    }

    @Test fun theEndComesWhileTurningOn() = runBlocking {
        val r = Run(tmp.newFolder()); val ends = ArrayList<File>()
        r.store.beforeSave = { ends += r.ends() }
        r.store.afterSave = { ends += r.ends() }
        r.consent.enable()
        assertTrue(r.reports.enabled && r.marked())
        staysOff("before the settings were saved", ends[0])
        val next = staysOff("before the marker", ends[1])
        next.consent.enable()
        next.fail(5)
        assertTrue("can be turned on again", next.reports.enabled && next.settings.current().errorReportEnabled)
        assertEquals(2, next.reports.waiting().size)
    }

    @Test fun whatCannotBeDeletedIsNotLookedAt() = runBlocking {
        val r = on()
        // From here on nothing in the directory can be made or deleted; the marker is gone by now.
        r.store.beforeSave = { r.dir.setWritable(false) }
        r.consent.disable()
        assertEquals("the case of this test", 2, r.queued().size)
        assertFalse(r.marked())
        val same = Run(r.ends().also { assertTrue(File(it, "reports").setWritable(false)) })
        assertEquals("the case of the next start", 2, same.queued().size)
        assertNull(same.reports.start()); assertNull(same.consent.reconcile())
        assertEquals("not read", emptyList<Report>(), same.reports.waiting())
        assertTrue("an earlier consent's reports are in the way", runCatching { same.consent.enable() }.isFailure)
        assertFalse(same.reports.enabled || same.settings.current().errorReportEnabled)
        staysOff("deleted at the next start", r.ends())
        Unit
    }

    /** One thing alone cannot be deleted, and a new marker could be written next to it. */
    @Test fun oneLeftoverKeepsReportsOff() = runBlocking {
        val r = on()
        r.consent.disable()
        val held = File(r.dir, "held"); held.mkdirs(); File(held, "x").writeText("x")
        assertTrue("the case of this test", held.setWritable(false) && !File(held, "x").delete())
        assertTrue(runCatching { r.consent.enable() }.exceptionOrNull() is IOException)
        assertFalse(r.reports.enabled || r.marked() || r.settings.current().errorReportEnabled)
        held.setWritable(true)
        r.consent.enable()
        assertTrue("once it is gone", r.reports.enabled && !held.exists())
    }

    /** Not even the marker can be deleted. */
    @Test fun nothingCanBeDeleted() = runBlocking {
        val r = on()
        r.dir.setWritable(false)
        r.consent.disable()
        r.dir.setWritable(true)
        assertEquals("the case of this test", 2, r.queued().size)
        staysOff("deleted at the next start", r.ends())
        Unit
    }

    @Test fun theSettingsCannotBeRead() = runBlocking {
        val before = on()
        val r = Run(before.ends()); val kept = r.queued()
        assertNotNull(r.reports.start())
        r.store.beforeRead = { throw IOException("x") }
        assertNull(runCatching { r.consent.reconcile() }.getOrNull())
        r.fail(2)
        assertFalse(r.reports.enabled)
        assertEquals("nothing new, nothing lost", kept, r.queued())
        assertEquals("nothing to send", emptyList<Report>(), r.reports.waiting())
        r.store.beforeRead = {}
        assertNull("not in this run any more", r.consent.reconcile())
        r.fail(3)
        assertEquals(kept, r.queued())
        // The user agreed and never took it back.
        val next = Run(r.ends())
        assertNull("a run that kept nothing says nothing about its end", next.reports.start())
        assertEquals(now, next.consent.reconcile())
        assertEquals(2, next.reports.waiting().size)
    }

    /** Turned off before the settings answer: at once, and the answer does not bring them back. */
    @Test fun offDoesNotWaitForTheSettings() = runBlocking {
        val r = on(); val answer = CompletableDeferred<Unit>(); val asked = CompletableDeferred<Unit>()
        r.store.beforeRead = { asked.complete(Unit); answer.await() }
        val compared = async(Dispatchers.IO) { r.consent.reconcile() }
        try {
            asked.await()
            val off = async(Dispatchers.IO) { r.consent.disable() }
            withTimeout(5_000) { while (r.reports.enabled || r.marked()) kotlinx.coroutines.delay(5) }
            r.fail(2)
            answer.complete(Unit); off.await()
        } finally {
            answer.complete(Unit)
        }
        assertNull(compared.await())
        assertFalse(r.dir.exists())
        staysOff("off", r.ends())
        Unit
    }

    /** What was on its way to the files when reports were turned off is not written under the next consent. */
    @Test fun offAndOnAgain() = runBlocking {
        val before = on()
        val r = Run(before.ends())
        val previous = r.reports.start()!!
        val end = ExitInfoReader { ExitRecord(it, ExitInfoReader.REASON_CRASH_NATIVE, 11, now - 1000) }
        assertEquals(now, r.consent.reconcile())
        ReportSamples.installed(r.reports) {
            val late = ArrayList<Runnable>(); val atOnce = ErrorReporter.executor
            fun retry() = ErrorReporter.reportRepeated(ErrorReporter.Repeating.SUMMARY, 7, ReportDomain.SUMMARY, ReportCode.TIMEOUT, null, bug(2))
            ErrorReporter.executor = Executor { late += it }
            ErrorReporter.report(ReportDomain.VOICE, ReportCode.EMBED, throwable = bug(1))
            repeat(Reports.REPEATS) { retry() }
            ErrorReporter.settled(ErrorReporter.Repeating.SUMMARY, 7)
            assertEquals(Reports.REPEATS + 2, late.size)
            runBlocking { r.consent.disable(); r.consent.enable() }
            ErrorReporter.executor = atOnce
            repeat(Reports.REPEATS - 1) { retry() }
            late.forEach { it.run() }
            assertEquals(emptyList<String>(), r.queued())
            end.read(previous, ReportSamples.VERSION, now - 30_000)!!.let(r.reports::exit)
            assertEquals("the end of a run before", emptyList<String>(), r.queued())
            retry()
            assertEquals("only what was counted since", listOf(ReportCode.TIMEOUT to 1), r.reports.waiting().map { it.code to it.count })
        }
    }

    /** The other half of the case above: without a break the same calls are all written. */
    @Test fun withoutABreakAllIsWritten() = runBlocking {
        val r = Run(on().ends())
        val previous = r.reports.start()!!
        val end = ExitInfoReader { ExitRecord(it, ExitInfoReader.REASON_CRASH_NATIVE, 11, now + 1000) }.read(previous, ReportSamples.VERSION, r.consent.reconcile()!!)
        r.reports.exit(end!!)
        assertEquals(3, r.queued().size)
    }
}

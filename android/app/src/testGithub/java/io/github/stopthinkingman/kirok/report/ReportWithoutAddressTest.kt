package io.github.stopthinkingman.kirok.report

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.PlainCipher
import io.github.stopthinkingman.kirok.ReportSamples
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.network.SendGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The GitHub edition as long as there is no relay: the feature is built in and has nowhere to send to. */
class ReportWithoutAddressTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Whoever asks for WorkManager with this one gets no further. */
    private val context = object : ContextWrapper(null) {
        var asked = 0
        override fun getApplicationContext(): Context { asked++; throw IllegalStateException("work was to be scheduled") }
    }

    @Test fun nothingIsScheduled() {
        assertTrue(BuildConfig.ENABLE_ERROR_REPORT); assertEquals("", BuildConfig.ERROR_REPORT_URL)
        assertFalse(ReportSending.offered)
        ReportSending.afterStart(context); ReportSending.soon(context); ReportSending.now(context)
        ReportSending.again(context, ReportSender.Next(1000)); ReportSending.again(context, ReportSender.Next(1000, forWifi = true))
        assertEquals(0, context.asked)
    }

    /** One run of the app after another as KirokApp does it: a start, failures, a crash. Nothing is written, nothing is scheduled. */
    @Test fun nothingIsKept() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }, PlainCipher()) {}
        try {
            val dir = File(tmp.root, "reports")
            val error = IllegalStateException("x").apply { stackTrace = arrayOf(StackTraceElement("io.github.stopthinkingman.kirok.Made", "up", null, 1)) }
            suspend fun run(leftover: Boolean) {
                val reports = ReportSamples.reports(dir).apply { onError = { ReportSending.soon(context) } }
                reports.start()
                assertEquals(leftover, reports.enabled)
                // Before the settings are read, too.
                reports.error(ReportDomain.TRANSCRIBE_ONDEVICE, ReportCode.ENGINE_FAILED, null, error, null)
                assertEquals(leftover, dir.exists())
                assertNull(ReportConsent(settings, reports, offered = ReportSending.offered) { ReportSamples.NOW }.reconcile())
                val end = reports.begin(ReportStage.ONDEVICE_STT)
                reports.error(ReportDomain.TRANSCRIBE_ONDEVICE, ReportCode.ENGINE_FAILED, null, error, null)
                reports.repeated("r1", ReportDomain.TRANSCRIBE_ONDEVICE, ReportCode.ENGINE_FAILED, null, error)
                end(); reports.crash(error)
                assertNull(reports.waitMs()); assertFalse(dir.exists()); assertFalse(settings.current().errorReportEnabled)
            }
            repeat(2) { run(leftover = false) }
            // The marker and the setting were left on by a build that had an address.
            ReportConsent(settings, ReportSamples.reports(dir), offered = true) { ReportSamples.NOW }.enable()
            assertTrue(File(dir, "enabled").isFile); assertTrue(settings.current().errorReportEnabled)
            run(leftover = true)
            run(leftover = false)
            assertEquals(0, context.asked)
        } finally { scope.cancel() }
    }

    /** Even with a consent and reports from a build that had an address, and a work that was still scheduled. */
    @Test fun nothingIsSent() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }, PlainCipher()) {}
        try {
            val dir = File(tmp.root, "reports")
            // Not thrown here: what comes from this package is a failure of the reporter itself.
            val error = IllegalStateException("x").apply { stackTrace = arrayOf(StackTraceElement("io.github.stopthinkingman.kirok.Made", "up", null, 1)) }
            val reports = ReportSamples.reports(dir)
            ReportConsent(settings, reports, offered = true) { ReportSamples.NOW }.enable()
            reports.error(ReportDomain.TRANSCRIBE_ONDEVICE, ReportCode.ENGINE_FAILED, null, error, null)
            assertEquals(1, reports.waiting().size)
            var calls = 0
            val http = OkHttpClient.Builder().addInterceptor { calls++; it.proceed(it.request()) }.build()
            val consent = ReportConsent(settings, reports, offered = ReportSending.offered) { ReportSamples.NOW }
            assertNull(ReportSender(BuildConfig.ERROR_REPORT_URL, "k", reports, { consent.reconcile() != null }, SendGate.OPEN, http).pass())
            assertEquals(0, calls); assertFalse(dir.exists()); assertFalse(settings.current().errorReportEnabled)
            consent.enable(); consent.disable()
            assertFalse(settings.current().errorReportEnabled || dir.exists())
        } finally { scope.cancel() }
    }
}

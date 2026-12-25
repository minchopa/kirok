package io.github.stopthinkingman.kirok.report

import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The only way to turn error reports on or off. They are on while the settings and the marker file ([Reports.hasMarker]) both
 * say so. Turning on writes the marker last and turning off deletes it first, so whatever is cut off in between ends as off.
 */
class ReportConsent(
    private val settings: SettingsRepository,
    private val reports: Reports?,
    /** False where there is no address to send to: then there is no switch either, and nothing may be collected. */
    private val offered: Boolean = true,
    private val cancelSending: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()
    private val saveOff: suspend () -> Unit = { settings.turnErrorReportsOff() }

    /** Only from the button under the text that says what is sent, what is not, and where it goes. */
    suspend fun enable() = withContext(NonCancellable) {
        lock.withLock {
            if (reports == null || !offered) return@withLock
            settings.turnErrorReportsOn(now(), VERSION)
            try {
                reports.turnOn()
            } catch (e: Exception) {
                try { off(saveOff) } catch (_: Exception) { }
                throw e
            }
        }
    }

    /** [save] writes to the settings that reports are off, perhaps with more. What it throws is thrown once reports are off. */
    suspend fun disable(save: suspend () -> Unit = saveOff) {
        // Not even waiting for the lock comes before this.
        reports?.turnOff()
        withContext(NonCancellable) { lock.withLock { off(save) } }
    }

    /** Each step whatever became of the one before. */
    private suspend fun off(save: suspend () -> Unit) {
        reports?.turnOff()
        try { cancelSending() } catch (_: Exception) { } // A work that is left asks [reconcile] before it sends.
        try { save() } finally { reports?.erase() }
    }

    /**
     * After the start of the process, which only looked at the marker. Consent to an older text is none. Never turns reports on.
     * Returns the time of the consent, or null when reports are off.
     */
    suspend fun reconcile(): Long? = lock.withLock {
        val s = try {
            settings.current()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            reports?.pause()
            return@withLock null
        }
        if (reports != null && offered && reports.hasMarker() && s.errorReportEnabled && s.errorReportConsentVersion == VERSION) {
            // Off although both say on: they could not be compared earlier in this run.
            return@withLock s.errorReportConsentAtMs.takeIf { reports.enabled }
        }
        if (s.errorReportEnabled || reports?.hasFiles() == true) {
            withContext(NonCancellable) { off(saveOff) }
        }
        null
    }

    companion object {
        /** Goes up when more is sent than the text said: everyone is asked again. */
        const val VERSION = 1
    }
}

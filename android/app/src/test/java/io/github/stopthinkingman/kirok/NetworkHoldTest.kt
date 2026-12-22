package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.NetworkHold
import io.github.stopthinkingman.kirok.data.budget.NetworkHold.Wake
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.data.db.ListSql
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.summaries.AutoRules
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v3.1 W4/W5: a Wi-Fi wait never arms retry timers and never touches the failure markers. */
class NetworkHoldTest {
    private val now = 1_765_000_000_000L

    @Test fun transcribeHoldOnlyWakesOnWifi() {
        assertEquals(setOf(Wake.TRANSCRIBE_WIFI), NetworkHold.afterTranscribePass(deferred = true, nextRetryDelayMs = null))
        assertEquals(setOf(Wake.TRANSCRIBE_WIFI, Wake.TRANSCRIBE_RETRY), NetworkHold.afterTranscribePass(deferred = true, nextRetryDelayMs = 60_000))
        assertEquals(setOf(Wake.TRANSCRIBE_RETRY), NetworkHold.afterTranscribePass(deferred = false, nextRetryDelayMs = 0))
        assertTrue(NetworkHold.afterTranscribePass(deferred = false, nextRetryDelayMs = null).isEmpty())
    }

    @Test fun summaryWifiWaitHasNoFiveMinuteRetry() {
        assertEquals(setOf(Wake.SUMMARY_WIFI), NetworkHold.afterSummaryPass(retryLater = false, wifiWait = true))
        // Even with a rate-limited extra in the same pass: only the Wi-Fi kick (the Wi-Fi pass re-decides the rest).
        assertEquals(setOf(Wake.SUMMARY_WIFI), NetworkHold.afterSummaryPass(retryLater = true, wifiWait = true))
        // Bridge off (PC unreachable): the usual 5-minute retry.
        assertEquals(setOf(Wake.SUMMARY_RETRY), NetworkHold.afterSummaryPass(retryLater = true, wifiWait = false))
        assertTrue(NetworkHold.afterSummaryPass(retryLater = false, wifiWait = false).isEmpty())
    }

    @Test fun heldRetryingRowLeavesTheRetryTimer() {
        // A due RETRYING row held for Wi-Fi becomes QUEUED (attempts kept): no RETRYING row → no retry delay → no timer.
        val retrying = RecordingEntity(
            id = 1, mediaUri = "u", displayName = "d", source = RecordingSource.VOICE, sizeBytes = 1, durationMs = 60_000,
            dateAddedSec = 1, state = RecordingState.RETRYING, attempts = 2, updatedAtMs = now - 3_600_000,
        )
        val held = retrying.copy(state = RecordingState.QUEUED, stateReason = WifiWait.REASON)
        assertEquals(0L, TranscribeQueue.nextRetryDelayMs(listOf(retrying), now))
        assertEquals(null, TranscribeQueue.nextRetryDelayMs(listOf(held), now))
        assertEquals(2, held.attempts)
        assertEquals(setOf(Wake.TRANSCRIBE_WIFI), NetworkHold.afterTranscribePass(true, TranscribeQueue.nextRetryDelayMs(listOf(held), now)))
        // Held rows are still runnable once Wi-Fi is back (not a failure, W5).
        assertTrue(TranscribeQueue.isRunnable(held))
    }

    @Test fun w6GateStillAppliesAfterTheWifiHoldIsReleased() {
        // An auto row held for Wi-Fi keeps autoEligible; when Wi-Fi comes back the upload gate (I1) runs first again,
        // so a folder switched off during the wait is never uploaded.
        val held = RecordingEntity(
            id = 1, mediaUri = "content://media/external/audio/media/1", displayName = "d", source = RecordingSource.VOICE,
            sizeBytes = 1, durationMs = 60_000, dateAddedSec = now / 1000, relativePath = "Recordings/Voice Recorder/",
            state = RecordingState.QUEUED, stateReason = WifiWait.REASON, autoEligible = true,
        )
        val source = io.github.stopthinkingman.kirok.data.db.WatchSourceEntity(
            id = 1, kind = "MEDIASTORE", relativePath = "Recordings/Voice Recorder/", displayName = "Voice", cutoffMs = 0,
        )
        assertTrue(io.github.stopthinkingman.kirok.worker.DetectionFilter.mayUpload(held, listOf(source), migrated = true, installMs = 0))
        // Folder removed during the wait → not uploaded.
        assertEquals(false, io.github.stopthinkingman.kirok.worker.DetectionFilter.mayUpload(held, emptyList(), migrated = true, installMs = 0))
        // Folder switched to excluded during the wait → not uploaded.
        assertEquals(false, io.github.stopthinkingman.kirok.worker.DetectionFilter.mayUpload(held, listOf(source.copy(mode = "EXCLUDE")), migrated = true, installMs = 0))
    }

    @Test fun rateLimitMarkerSurvivesAWifiWait() {
        // The summary worker writes nothing on a Wi-Fi hold, so the row is the same object before and after.
        val row = SummaryEntity(
            recordingId = 1, templateKey = "builtin:lecture", templateName = "강의", templateHash = "", type = "lecture",
            state = SummaryEntity.STATE_PENDING, stateReason = AutoRules.RATE_LIMITED_REASON, updatedAtMs = now - 10 * 60_000, attempts = 1,
        )
        val afterHold = row // W5: no write
        assertEquals(AutoRules.extraWaiting(row, now), AutoRules.extraWaiting(afterHold, now))
        assertEquals(AutoRules.extraRateLimited(row), AutoRules.extraRateLimited(afterHold))
        assertTrue(AutoRules.extraWaiting(afterHold, now))
        assertEquals(false, AutoRules.extraWaiting(afterHold, now + 60 * 60_000))
    }

    @Test fun waitingCountCountsUploadsAndSummaries() {
        fun r(id: Long, st: RecordingState, t: String? = null, i: String? = null) = RecordingEntity(
            id = id, mediaUri = "u$id", displayName = "d", source = RecordingSource.VOICE, sizeBytes = 1, durationMs = 1,
            dateAddedSec = 1, state = st, transcriptText = t, interactionId = i,
        )
        val rows = listOf(
            r(9, RecordingState.QUEUED).copy(deletedAtMs = 1), r(10, RecordingState.SUMMARY_PENDING), r(11, RecordingState.QUEUED, "t"),
            r(1, RecordingState.QUEUED), r(2, RecordingState.RETRYING), r(3, RecordingState.SUMMARY_PENDING, "t"),
            r(4, RecordingState.TRANSCRIBED, "t"), r(5, RecordingState.DONE, "t"), r(6, RecordingState.SKIPPED),
            // A submitted job is only polled (not held): not counted.
            r(7, RecordingState.QUEUED, i = "interactions/1"),
            r(8, RecordingState.NEEDS_ACTION),
        )
        BackupTestDb().use { db ->
            rows.forEach { e ->
                BackupSamples.recording(db, e.id, deleted = e.deletedAtMs, transcript = null)
                db.exec("UPDATE recordings SET state = ?, transcriptText = ?, interactionId = ? WHERE id = ?",
                    listOf(e.state.name, e.transcriptText, e.interactionId, e.id))
            }
            assertEquals(4L, (db.query(ListSql.WIFI_WAIT_COUNT).single().values.single() as Number).toLong())
        }
    }
}

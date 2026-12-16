package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.*
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.worker.summaryMeta
import org.junit.Assert.assertEquals
import org.junit.Test

class SummaryPlannerTest {
    @Test fun callFolderProtectsAuto() {
        val rec = RecordingEntity(id = 1, mediaUri = "u", displayName = "call.m4a", source = RecordingSource.CALL,
            relativePath = "Recordings/Call/", sizeBytes = 1, durationMs = 60000, dateAddedSec = 1, state = RecordingState.TRANSCRIBED)
        val s = AppSettings(bridgeCapabilities = BridgeCapabilities(autoInterview = true))
        fun wire(settings: AppSettings) = SummaryPlanner.resolve(rec, null, settings) { null }.wire
        assertEquals("auto", wire(s))
        assertEquals("call", rec.summaryMeta(emptyList()).folderType)
        assertEquals("call", wire(s.copy(lockCalls = true)))
        assertEquals("call", wire(AppSettings()))
    }
}

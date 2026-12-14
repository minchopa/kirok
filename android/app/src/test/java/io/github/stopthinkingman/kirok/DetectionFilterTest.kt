package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.awaitsManualProcessing
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.sources.SourceMigration
import io.github.stopthinkingman.kirok.worker.IngestCandidate
import io.github.stopthinkingman.kirok.worker.IngestEngine
import io.github.stopthinkingman.kirok.worker.PeriodicScanWorker
import io.github.stopthinkingman.kirok.worker.StabilityCheck
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Detection rules, rewritten for v3 (V3_PLAUD_PLAN.md §4.2): the v2 `DetectionFilter.decide` cases now run through
 * the folder migration + [IngestEngine]. Behaviour change by design (§11-6): files before the cut-off are no longer
 * listed as Hold/Skip rows — they get no row at all (I2). The frozen v2 rules live in `v2ref/` for SourceMigratorTest.
 */
class DetectionFilterTest {
    private val install = 1_700_000_000_000L
    private val settings = AppSettings(consentGiven = true, installTimestampMs = install)

    private enum class Out { QUEUED, SKIPPED, HELD, NONE }

    private fun candidate(name: String, path: String, durationMs: Long = 60_000, addedSec: Long = install / 1000 + 10) =
        IngestCandidate("content://media/external/audio/media/1", name, path, "external_primary", "audio/mp4", 1000, durationMs, addedSec * 1000, null)

    private fun IngestCandidate.copyModifiedSec(sec: Long) = copy(modifiedMs = sec.takeIf { it > 0 }?.times(1000))

    /** One candidate through the v3 pipeline with sources migrated from the given v2 settings. */
    private fun decide(c: IngestCandidate, s: AppSettings = settings): Pair<Out, RecordingEntity?> = runBlocking {
        val sources = SourceMigration.plan(s, install).mapIndexed { i, e -> e.copy(id = i + 1L) }
        val port = FakeIngestPort(sources, s)
        IngestEngine(port, FakeProbe(), java.time.ZoneOffset.UTC).run(listOf(c))
        val row = port.rows.values.singleOrNull()
        val out = when {
            row == null -> Out.NONE
            row.state == RecordingState.QUEUED -> Out.QUEUED
            row.state == RecordingState.SKIPPED -> Out.SKIPPED
            else -> Out.HELD
        }
        out to row
    }

    @Test
    fun newCallAndVoiceAreQueued() {
        assertEquals(Out.QUEUED, decide(candidate("통화 녹음 홍길동_241213_153012.m4a", "Recordings/Call/")).first)
        assertEquals(Out.QUEUED, decide(candidate("음성 001.m4a", "Recordings/Voice Recorder/")).first)
    }

    @Test
    fun underTenSecondsSkipped() {
        val (out, row) = decide(candidate("음성 002.m4a", "Recordings/Voice Recorder/", durationMs = 9_999))
        assertEquals(Out.SKIPPED, out)
        assertTrue(row!!.autoEligible)
        assertEquals(Out.QUEUED, decide(candidate("음성 002.m4a", "Recordings/Voice Recorder/", durationMs = 10_000)).first)
    }

    @Test
    fun preInstallRecordingsNotAutoProcessed() {
        // v2: SKIPPED row (manual only). v3: no row at all (I2) — import it explicitly via "넣지 않은 파일".
        assertEquals(Out.NONE, decide(candidate("음성 003.m4a", "Recordings/Voice Recorder/", addedSec = install / 1000 - 1)).first)
    }

    @Test
    fun copiedOldRecordingIsHeldNotQueued() {
        // added after install, but the filename says it was recorded in 2022 (install is Nov 2023): never billed
        assertEquals(Out.NONE, decide(candidate("통화 녹음 홍길동_220101_090000.m4a", "Recordings/Call/")).first)
        assertEquals(Out.QUEUED, decide(candidate("통화 녹음 홍길동_241213_153012.m4a", "Recordings/Call/")).first)
    }

    @Test
    fun oldDateModifiedIsHeld() {
        val c = candidate("음성 010.m4a", "Recordings/Voice Recorder/").copyModifiedSec(install / 1000 - 60)
        assertEquals(Out.NONE, decide(c).first)
        // unknown (0) or after install → queued
        assertEquals(Out.QUEUED, decide(c.copyModifiedSec(0)).first)
        assertEquals(Out.QUEUED, decide(c.copyModifiedSec(install / 1000 + 5)).first)
    }

    @Test
    fun heldRecordingIsListedForManualProcessing() {
        val base = io.github.stopthinkingman.kirok.data.db.RecordingEntity(
            mediaUri = "u", displayName = "d", source = io.github.stopthinkingman.kirok.data.model.RecordingSource.CALL,
            sizeBytes = 1, durationMs = 1, dateAddedSec = 1,
            state = io.github.stopthinkingman.kirok.data.model.RecordingState.DETECTED, autoEligible = false,
        )
        assertTrue(base.awaitsManualProcessing)
        assertFalse(base.copy(autoEligible = true).awaitsManualProcessing)
        assertTrue(base.copy(state = io.github.stopthinkingman.kirok.data.model.RecordingState.SKIPPED, autoEligible = true).awaitsManualProcessing)
        assertFalse(base.copy(state = io.github.stopthinkingman.kirok.data.model.RecordingState.QUEUED).awaitsManualProcessing)
        // held rows are manually processable
        assertTrue(io.github.stopthinkingman.kirok.data.model.RecordingStateMachine.canTransition(
            io.github.stopthinkingman.kirok.data.model.RecordingState.DETECTED, io.github.stopthinkingman.kirok.data.model.RecordingState.QUEUED))
    }

    @Test
    fun switchesPerSource() {
        assertEquals(Out.SKIPPED, decide(candidate("통화 녹음 a_241213_153012.m4a", "Recordings/Call/"), settings.copy(autoCall = false)).first)
        assertEquals(Out.SKIPPED, decide(candidate("음성 004.m4a", "Recordings/Voice Recorder/"), settings.copy(autoVoice = false)).first)
    }

    @Test
    fun otherFoldersIgnored() {
        assertEquals(Out.NONE, decide(candidate("song.mp3", "Music/")).first)
        assertEquals(Out.NONE, decide(candidate("음성 001.m4a", "Recordings/Voice Recorder/").copy(relativePath = null)).first)
    }

    @Test
    fun pendingIgnored() {
        assertEquals(Out.NONE, decide(candidate("음성 005.m4a", "Recordings/Voice Recorder/").copy(isPending = true)).first)
        assertEquals(Out.NONE, decide(candidate("음성 005.m4a", "Recordings/Voice Recorder/").copy(sizeBytes = 0)).first)
    }

    @Test
    fun stabilityRequiresTwoEqualSamples() {
        val stable = StabilityCheck.stable(mapOf("a" to 10L, "b" to 10L, "c" to 0L), mapOf("a" to 10L, "b" to 12L, "c" to 0L))
        assertEquals(setOf("a"), stable)
    }

    @Test
    fun stallBannerAfterOneHour() {
        val now = 10_000_000_000L
        assertFalse(PeriodicScanWorker.isStalled(now - 30 * 60_000, 0, now))
        assertTrue(PeriodicScanWorker.isStalled(now - 61 * 60_000, 0, now))
        assertFalse(PeriodicScanWorker.isStalled(0, 0, now))
        // freshly onboarded: no banner until an hour has passed
        assertFalse(PeriodicScanWorker.isStalled(0, now - 10 * 60_000, now))
    }

    @Test
    fun defaults() {
        val d = AppSettings()
        assertEquals(listOf("Recordings/Voice Recorder/", "Recordings/Call/"), d.watchFolders)
        assertEquals(listOf("agy", "claude", "codex"), d.providerPriority)
        assertEquals(10, d.minDurationSec)
        assertTrue(d.autoCall && d.autoVoice)
        assertFalse(d.consentGiven)
    }

    // ---- v2: folder rules (exclusions, activation time)

    @Test
    fun excludedChildFolderIsIgnored() {
        val s = settings.copy(watchFolders = listOf("Recordings/"), excludedFolders = listOf("Recordings/Call/"))
        assertEquals(Out.NONE, decide(candidate("통화 녹음 홍길동_241213_153012.m4a", "Recordings/Call/"), s).first)
        assertEquals(Out.NONE, decide(candidate("통화 녹음 홍길동_241213_153012.m4a", "recordings/call/sub/"), s).first)
        assertEquals(Out.QUEUED, decide(candidate("음성 001.m4a", "Recordings/Voice Recorder/"), s).first)
        // parent rule matches regardless of case
        assertEquals(Out.QUEUED, decide(candidate("음성 001.m4a", "RECORDINGS/Voice Recorder/"), s).first)
    }

    @Test
    fun filesAddedBeforeFolderWasEnabledAreHeld() {
        val enabledAt = install + 7 * 24 * 3600 * 1000L
        val s = settings.copy(
            watchFolders = AppSettings.DEFAULT_FOLDERS + "KakaoTalk/Call/",
            watchFolderSince = mapOf("KakaoTalk/Call/" to enabledAt),
        )
        // a week of older files in the newly enabled folder: never auto-billed (v3: not even listed)
        assertEquals(Out.NONE, decide(candidate("음성 100.m4a", "KakaoTalk/Call/", addedSec = enabledAt / 1000 - 3600), s).first)
        assertEquals(Out.QUEUED, decide(candidate("음성 101.m4a", "KakaoTalk/Call/", addedSec = enabledAt / 1000 + 5), s).first)
        // default folders without an entry keep using the install time (existing users unaffected)
        assertEquals(Out.QUEUED, decide(candidate("음성 102.m4a", "Recordings/Voice Recorder/"), s).first)
    }

    @Test
    fun safFoldersSkipFolderRules() {
        val tree = "content://sd/tree/recordings"
        val s = settings.copy(watchFolders = emptyList(), safTreeUris = listOf(tree))
        val c = candidate("음성 001.m4a", "SD/x/").copy(uri = "$tree/document/1", relativePath = null, volume = null, dateAddedMs = null, modifiedMs = install + 10_000, fromSaf = true)
        assertEquals(Out.QUEUED, decide(c, s).first)
        // a document outside every registered tree is never ingested
        assertEquals(Out.NONE, decide(c.copy(uri = "content://other/tree/x/document/1"), s).first)
    }

    @Test
    fun existingSafAudioIsHeldWhenTreeIsAdded() {
        val tree = "content://sd/tree/recordings"
        val s = settings.copy(watchFolders = emptyList(), safTreeUris = listOf(tree), safSince = mapOf(tree to install + 20_000))
        val audio = candidate("음성 001.m4a", "SD/x/").copy(uri = "$tree/document/1", relativePath = null, volume = null, dateAddedMs = null, modifiedMs = install + 10_000, fromSaf = true)
        assertEquals(Out.NONE, decide(audio, s).first)
        assertEquals(Out.QUEUED, decide(audio.copy(modifiedMs = install + 21_000), s).first)
    }

    @Test
    fun reenabledChildHoldsAudioAddedDuringExclusion() {
        val rules = io.github.stopthinkingman.kirok.data.folders.FolderRules
        val off = io.github.stopthinkingman.kirok.data.folders.FolderRules.State(listOf("Recordings/"), listOf("Recordings/Call/"), emptyMap())
        val on = rules.toggle(off, "recordings/call/", true, install + 20_000)
        val s = settings.copy(watchFolders = on.watch, excludedFolders = on.excluded, watchFolderSince = on.since)
        assertEquals(Out.NONE, decide(candidate("음성 001.m4a", "Recordings/Call/"), s).first)
        assertEquals(Out.QUEUED, decide(candidate("음성 001.m4a", "Recordings/Memo/"), s).first)
    }

}

package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.model.RecorderFilenameParser
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.sources.SourceMigration
import io.github.stopthinkingman.kirok.data.sources.SourceRules
import io.github.stopthinkingman.kirok.v2ref.V2Candidate
import io.github.stopthinkingman.kirok.v2ref.V2Decision
import io.github.stopthinkingman.kirok.v2ref.V2DetectionFilter
import io.github.stopthinkingman.kirok.worker.DetectionFilter
import io.github.stopthinkingman.kirok.worker.IngestGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** §3.5: after DataStore → watch_sources, the same files are auto-processed as in v2. */
class SourceMigratorTest {
    private val install = 1_700_000_000_000L
    private val zone = ZoneOffset.UTC

    private val samples = listOf(
        AppSettings(consentGiven = true, installTimestampMs = install),
        AppSettings(
            consentGiven = true, installTimestampMs = install,
            watchFolders = listOf("Recordings/", "KakaoTalk/Call/"), excludedFolders = listOf("Recordings/Call/"),
            watchFolderSince = mapOf("KakaoTalk/Call/" to install + 86_400_000L),
        ),
        AppSettings(
            consentGiven = true, installTimestampMs = install, watchFolders = listOf("Recordings/Voice Recorder/", "Music/Memo/"),
            watchFolderSince = mapOf("Music/Memo/" to install + 3 * 86_400_000L), excludedFolders = listOf("Music/Memo/Old/"),
        ),
    )

    private val paths = listOf(
        "Recordings/Voice Recorder/", "Recordings/Call/", "Recordings/Call/Sub/", "Recordings/Memo/", "KakaoTalk/Call/",
        "Music/Memo/", "Music/Memo/Old/", "Music/", "Download/",
    )
    private val names = listOf("음성 001.m4a", "통화 녹음 홍길동_231201_101010.m4a", "통화 녹음 홍길동_220101_090000.m4a", "meeting.mp3")
    private val addedOffsets = listOf(-86_400_000L, -1_000L, 0L, 1_000L, 86_400_000L + 1_000, 2 * 86_400_000L, 5 * 86_400_000L)
    private val modifiedOffsets = listOf<Long?>(null, -120_000L, 30_000L)

    @Test fun v3AdmitsExactlyWhatV2Queued() {
        var checked = 0
        var queued = 0
        var tightenedCount = 0
        for (s in samples) {
            val sources = SourceMigration.plan(s, install).mapIndexed { i, e -> e.copy(id = i + 1L) }
            for (p in paths) for (n in names) for (a in addedOffsets) for (m in modifiedOffsets) {
                val added = install + a
                val modified = m?.let { install + a + it }
                val v2c = V2Candidate("u", n, p, "audio/mp4", 1000, 60_000, added / 1000, dateModifiedSec = (modified ?: 0) / 1000)
                val parsed = RecorderFilenameParser.parse(n, p)
                val v2 = V2DetectionFilter.decide(v2c, parsed, s, zone = zone)
                val source = SourceRules.governingMediaStore(sources, p, "external_primary")
                val v3 = IngestGate.evaluate(
                    IngestGate.FileTimes(added, modified, parsed.recordedAt?.atZone(zone)?.toInstant()?.toEpochMilli()),
                    source, s.installTimestampMs, globalAuto = true,
                )
                val v3Auto = v3 is IngestGate.Verdict.Admit && v3.auto
                val v2Queue = v2 == V2Decision.Queue
                val label = "settings#${samples.indexOf(s)} $p $n added=$a modified=$m"
                // Never more permissive than v2.
                if (v3Auto) assertTrue(label, v2Queue)
                // Equal, except the one intended tightening: v2 compared file/name times with the install time only,
                // v3 with the folder's own cut-off. A file whose content predates the folder activation is old.
                val nameMs = parsed.recordedAt?.atZone(zone)?.toInstant()?.toEpochMilli()
                val cutoff = source?.cutoffMs ?: install
                val tightened = listOfNotNull(modified, nameMs).any { it in install until cutoff }
                if (!tightened) assertEquals(label, v2Queue, v3Auto) else { assertFalse(label, v3Auto); if (v2Queue) tightenedCount++ }
                checked++
                if (v3Auto) queued++
            }
        }
        assertTrue(checked > 1000)
        assertTrue(queued > 50) // the sample is not trivially "nothing passes"
        assertTrue(tightenedCount < queued / 4)
    }

    @Test fun planMapsEveryV2Setting() {
        val tree = "content://com.android.externalstorage.documents/tree/1234-ABCD%3ARec"
        val s = samples[1].copy(safTreeUris = listOf(tree), safSince = mapOf(tree to install + 5))
        val plan = SourceMigration.plan(s, install + 99)
        assertEquals(4, plan.size)
        val kakao = plan.single { it.relativePath == "KakaoTalk/Call/" }
        assertEquals(install + 86_400_000L, kakao.cutoffMs)
        assertEquals(WatchSourceEntity.PRESET_INSTALL, kakao.cutoffPreset)
        assertEquals(WatchSourceEntity.VOLUME_PRIMARY, kakao.volume)
        assertEquals(WatchSourceEntity.MODE_EXCLUDE, plan.single { it.relativePath == "Recordings/Call/" }.mode)
        val saf = plan.single { it.kind == WatchSourceEntity.KIND_SAF }
        assertFalse(saf.recursive) // v2 scanned one level only
        assertEquals(install + 5, saf.cutoffMs)
        assertEquals("Rec", saf.displayName)
        // never a cut-off before install (no unconfirmed past cut-off)
        assertTrue(plan.all { it.cutoffMs >= install })
    }

    @Test fun backfillKeepsQueuedV2RowsUploadable() {
        val s = AppSettings(consentGiven = true, installTimestampMs = install)
        val sources = SourceMigration.plan(s, install).mapIndexed { i, e -> e.copy(id = i + 1L) }
        val row = RecordingEntity(
            id = 9, mediaUri = "content://media/external/audio/media/9", displayName = "음성 009.m4a",
            relativePath = "Recordings/Voice Recorder/", source = RecordingSource.VOICE, sizeBytes = 1, durationMs = 60_000,
            dateAddedSec = install / 1000 + 100, recordedAtMs = install + 50_000, state = RecordingState.QUEUED,
        )
        assertFalse("not migrated → closed", DetectionFilter.mayUpload(row, sources, migrated = false, installMs = install))
        val filled = SourceMigration.backfill(row, sources)!!
        assertEquals(1L, filled.sourceId)
        assertEquals(install + 50_000, filled.contentTimeMs)
        assertTrue(DetectionFilter.mayUpload(filled, sources, migrated = true, installMs = install))
        // without sourceId the gate looks the source up by path once more
        assertTrue(DetectionFilter.mayUpload(row, sources, migrated = true, installMs = install))
        // re-running is a no-op
        assertNull(SourceMigration.backfill(filled, sources))
        // an auto row whose folder is gone: closed
        assertFalse(DetectionFilter.mayUpload(row.copy(relativePath = "Download/"), sources, migrated = true, installMs = install))
        assertFalse(DetectionFilter.mayUpload(filled, sources.map { it.copy(enabled = false) }, migrated = true, installMs = install))
    }
}

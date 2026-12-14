package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.WatchSourceDao
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.sources.CutoffPolicy
import io.github.stopthinkingman.kirok.data.sources.PastCutoffNotConfirmed
import io.github.stopthinkingman.kirok.data.sources.SourceOverlap
import io.github.stopthinkingman.kirok.data.sources.SourceRules
import io.github.stopthinkingman.kirok.data.sources.WatchSourceRepository
import io.github.stopthinkingman.kirok.util.MediaUris
import io.github.stopthinkingman.kirok.worker.SafWalker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class SourcesMiscTest {
    // ---- MediaUris (§5.4)
    @Test fun canonicalMediaUris() {
        assertEquals("content://media/external/audio/media/42", MediaUris.canonical("content://media/external_primary/audio/media/42"))
        assertEquals("content://media/external/audio/media/42", MediaUris.canonical("content://media/1234-abcd/audio/media/42"))
        assertEquals("content://media/external/audio/media/42", MediaUris.canonical("content://media/external/audio/media/42"))
        assertEquals("content://media/external/audio/media/42", MediaUris.canonical("content://media/external_primary/audio/media/42?x=1"))
        val saf = "content://com.android.externalstorage.documents/tree/primary%3AR/document/primary%3AR%2Fa.m4a"
        assertEquals(saf, MediaUris.canonical(saf))
        assertFalse(MediaUris.isMediaStore(saf))
        assertEquals("1234-abcd", MediaUris.volumeOf("content://media/1234-abcd/audio/media/1"))
    }

    // ---- SafWalker (§3.3)
    private fun dir(id: String) = SafWalker.Doc(id, id.substringAfterLast('/'), SafWalker.DIR_MIME, 0, 0, true)
    private fun file(id: String, mime: String? = "audio/mp4") = SafWalker.Doc(id, id.substringAfterLast('/'), mime, 10, 1, false)

    @Test fun walkerRecursesWithLimits() {
        val tree = mapOf(
            "r" to listOf(dir("r/a"), dir("r/.hidden"), dir("r/Android"), file("r/1.m4a"), file("r/x.txt", "text/plain"), file("r/2.amr", "application/octet-stream")),
            "r/a" to listOf(dir("r/a/b"), file("r/a/3.mp3", null)),
            "r/a/b" to listOf(file("r/a/b/4.wav")),
            "r/.hidden" to listOf(file("r/.hidden/5.m4a")),
            "r/Android" to listOf(file("r/Android/6.m4a")),
        )
        val lister = SafWalker.Lister { tree[it].orEmpty() }
        val all = SafWalker.walk("r", true, lister)
        assertEquals(setOf("r/1.m4a", "r/2.amr", "r/a/3.mp3", "r/a/b/4.wav"), all.files.map { it.docId }.toSet())
        assertFalse(all.truncated)
        assertEquals(setOf("r/1.m4a", "r/2.amr"), SafWalker.walk("r", false, lister).files.map { it.docId }.toSet())
    }

    @Test fun walkerDepthDocAndTimeLimits() {
        // depth: a chain of 8 folders, files only reachable up to depth 5
        val deep = SafWalker.Lister { id -> val d = id.count { it == '/' }; listOf(dir("$id/d"), file("$id/f$d.m4a")) }
        val files = SafWalker.walk("r", true, deep).files
        assertEquals(SafWalker.MAX_DEPTH + 1, files.size)
        // doc cap
        val wide = SafWalker.Lister { (1..6000).map { file("r/$it.m4a") } }
        val capped = SafWalker.walk("r", true, wide)
        assertTrue(capped.truncated)
        assertEquals(SafWalker.MAX_DOCS, capped.files.size)
        // slow provider: stop after a folder takes > 10 s
        var t = 0L
        val slow = SafWalker.Lister { t += 11_000; listOf(file("r/1.m4a")) }
        assertTrue(SafWalker.walk("r", true, slow) { t }.truncated)
        // provider error
        val err = SafWalker.walk("r", true, { throw SecurityException("revoked") })
        assertNotNull(err.error)
    }

    // ---- SourceRules (§3.3)
    @Test fun governingSourceRules() {
        val parent = IngestSamples.source(1, "Recordings/")
        val child = IngestSamples.source(2, "Recordings/Call/").copy(enabled = false)
        val sd = IngestSamples.source(3, "Recordings/").copy(volume = "1234-abcd")
        val all = listOf(parent, child, sd)
        assertEquals(1L, SourceRules.governingMediaStore(all, "Recordings/Voice/", "external_primary")?.id)
        // a paused child does not hand over to its parent
        assertEquals(2L, SourceRules.governingMediaStore(all, "Recordings/Call/x/", "external_primary")?.id)
        assertEquals(3L, SourceRules.governingMediaStore(all, "recordings/voice/", "1234-ABCD")?.id)
        // tie: EXCLUDE wins
        val tie = listOf(parent, IngestSamples.source(4, "Recordings/", mode = WatchSourceEntity.MODE_EXCLUDE))
        assertNull(SourceRules.governingMediaStore(tie, "Recordings/a/", "external_primary"))
        assertEquals("external_primary" to "Recordings/Call/", SourceRules.fileLocation("com.android.externalstorage.documents", "primary:Recordings/Call/a.m4a"))
        assertEquals("1234-abcd" to "Music/", SourceRules.locationFromTreeDocId("com.android.externalstorage.documents", "1234-ABCD:Music"))
        assertNull(SourceRules.fileLocation("com.google.drive", "primary:Recordings/a.m4a"))
    }

    // ---- I4: past cut-offs need the count/cost confirmation
    private class FakeDao : WatchSourceDao {
        val rows = linkedMapOf<Long, WatchSourceEntity>()
        var next = 1L
        val flow = MutableStateFlow<List<WatchSourceEntity>>(emptyList())
        override suspend fun all() = rows.values.toList()
        override fun observeAll() = flow
        override suspend fun get(id: Long) = rows[id]
        override suspend fun insert(e: WatchSourceEntity): Long { val id = next++; rows[id] = e.copy(id = id); return id }
        override suspend fun update(e: WatchSourceEntity) { rows[e.id] = e }
        override suspend fun delete(id: Long) { rows.remove(id) }
        override suspend fun deleteAll() = rows.clear()
    }

    @Test fun i4PastCutoffRequiresConfirmation() = runBlocking {
        val now = 1_800_000_000_000L
        val dao = FakeDao()
        val repo = WatchSourceRepository(dao, clock = { now })
        val d7 = CutoffPolicy.forPreset(WatchSourceEntity.PRESET_D7, now)
        val base = IngestSamples.source(0, "Meetings/", d7).copy(cutoffPreset = WatchSourceEntity.PRESET_D7)
        try { repo.register(base); fail("past cut-off stored without confirmation") } catch (_: PastCutoffNotConfirmed) {}
        assertTrue(dao.rows.isEmpty())
        val id = repo.register(base.copy(cutoffConfirmedAtMs = now))
        // "지금 이후" needs no confirmation
        repo.register(IngestSamples.source(0, "Other/", now))
        // moving an existing cut-off further into the past needs a new confirmation
        val stored = dao.rows.getValue(id)
        try { repo.update(stored.copy(cutoffMs = d7 - 86_400_000L, cutoffConfirmedAtMs = null)); fail() } catch (_: PastCutoffNotConfirmed) {}
        // moving it later is always allowed
        repo.update(stored.copy(cutoffMs = now + 1, cutoffConfirmedAtMs = null))
        assertEquals(now + 1, dao.rows.getValue(id).cutoffMs)
        // same folder twice
        try { repo.register(IngestSamples.source(0, "meetings/", now)); fail() } catch (_: SourceOverlap) {}
    }

    @Test fun cutoffPresets() {
        val now = 1_800_000_012_345L
        assertEquals(now, CutoffPolicy.forPreset(WatchSourceEntity.PRESET_NOW, now))
        val d30 = CutoffPolicy.forPreset(WatchSourceEntity.PRESET_D30, now)
        assertEquals(0L, d30 % 60_000)
        assertTrue(now - d30 in 30 * 86_400_000L..30 * 86_400_000L + 60_000)
        assertEquals(
            LocalDate.of(2026, 12, 7).atStartOfDay(ZoneOffset.ofHours(9)).toInstant().toEpochMilli(),
            CutoffPolicy.forPreset(WatchSourceEntity.PRESET_CUSTOM, now, LocalDate.of(2026, 12, 7), ZoneOffset.ofHours(9)),
        )
        assertFalse(CutoffPolicy.isPast(now - 30_000, now))
        assertTrue(CutoffPolicy.isPast(now - 61_000, now))
    }

    @Test fun removeKeepsGrantWhileRecordingsUseIt() = runBlocking {
        val released = mutableListOf<String>()
        var live = true
        val dao = FakeDao()
        val repo = WatchSourceRepository(dao, hasLiveRecordings = { _, _ -> live }, releaseTree = { released += it }, clock = { 5 })
        val id = repo.register(IngestSamples.saf(0, "content://x/tree/a", cutoff = 10))
        repo.remove(id)
        assertEquals(5L, dao.rows.getValue(id).removedAtMs)
        assertFalse(dao.rows.getValue(id).enabled)
        assertTrue(released.isEmpty())
        live = false
        repo.remove(id)
        assertNull(dao.rows[id])
        assertEquals(listOf("content://x/tree/a"), released)
    }
}

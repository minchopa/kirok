package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.folders.AudioRow
import io.github.stopthinkingman.kirok.data.folders.FolderRules
import io.github.stopthinkingman.kirok.data.folders.FolderScanner
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderRulesTest {
    private val watch = listOf("Recordings/")
    private val install = 1_700_000_000_000L

    @Test
    fun parentCoversChildrenCaseInsensitive() {
        assertTrue(FolderRules.isWatched("Recordings/Call/", watch, emptyList()))
        assertTrue(FolderRules.isWatched("recordings/call", watch, emptyList()))
        assertTrue(FolderRules.isWatched("/Recordings/Voice Recorder/", watch, emptyList()))
        assertFalse(FolderRules.isWatched("Music/", watch, emptyList()))
        assertFalse(FolderRules.isWatched("RecordingsOld/", watch, emptyList())) // prefix must end at a segment
        assertFalse(FolderRules.isWatched(null, watch, emptyList()))
    }

    @Test
    fun longestRuleWins() {
        val excluded = listOf("Recordings/Call/")
        assertFalse(FolderRules.isWatched("Recordings/Call/", watch, excluded))
        assertFalse(FolderRules.isWatched("Recordings/Call/Sub/", watch, excluded))
        assertTrue(FolderRules.isWatched("Recordings/Voice Recorder/", watch, excluded))
        // a deeper watch rule under an excluded parent turns it back on
        val w2 = watch + "Recordings/Call/VIP/"
        assertTrue(FolderRules.isWatched("Recordings/Call/VIP/", w2, excluded))
        assertEquals("Recordings/Call/VIP/", FolderRules.governingFolder("recordings/call/vip/x/", w2, excluded))
        // tie: exclusion wins
        assertFalse(FolderRules.isWatched("Recordings/", watch, listOf("recordings")))
    }

    @Test
    fun toggleChildUnderWatchedParentUsesExclusion() {
        val s0 = FolderRules.State(watch, emptyList(), emptyMap())
        val off = FolderRules.toggle(s0, "Recordings/Call", on = false, nowMs = 5)
        assertEquals(listOf("Recordings/"), off.watch)
        assertEquals(listOf("Recordings/Call/"), off.excluded)
        assertTrue(FolderRules.inheritedFromParent("Recordings/Voice Recorder/", off.watch, off.excluded))
        val on = FolderRules.toggle(off, "Recordings/Call/", on = true, nowMs = 9)
        assertEquals(emptyList<String>(), on.excluded)
        assertEquals(listOf("Recordings/", "Recordings/Call/"), on.watch)
        assertEquals(9L, on.since["Recordings/Call/"])
    }

    @Test
    fun toggleNewFolderRecordsActivationTime() {
        val s0 = FolderRules.State(AppSettings.DEFAULT_FOLDERS, emptyList(), emptyMap())
        val on = FolderRules.toggle(s0, "KakaoTalk/Call", on = true, nowMs = install + 1000)
        assertTrue("KakaoTalk/Call/" in on.watch)
        assertEquals(install + 1000, on.since["KakaoTalk/Call/"])
        val off = FolderRules.toggle(on, "kakaotalk/call/", on = false, nowMs = install + 2000)
        assertFalse(off.watch.any { it.equals("KakaoTalk/Call/", true) })
        assertNull(off.since["KakaoTalk/Call/"])
        assertTrue(off.excluded.isEmpty())
    }

    @Test
    fun missingActivationTimeMeansInstallTime() {
        // existing v1 users have watch folders but no `watchFolderSince` entries
        assertEquals(install, FolderRules.activeSince("Recordings/Call/", emptyMap(), install))
        assertEquals(install + 5, FolderRules.activeSince("Recordings/Call/", mapOf("recordings/call/" to install + 5), install))
        // never earlier than install
        assertEquals(install, FolderRules.activeSince("Recordings/Call/", mapOf("Recordings/Call/" to 1L), install))
        val s = AppSettings(installTimestampMs = install, watchFolderSince = mapOf("Recordings/Call/" to install + 99))
        assertEquals(install + 99, s.folderActiveSinceMs("Recordings/Call/"))
        assertEquals(install, s.folderActiveSinceMs("Recordings/Voice Recorder/"))
    }

    @Test
    fun classifiesRecordingAndOtherAudioFolders() {
        assertTrue(FolderRules.isRecordingFolder("Recordings/Anything/", 3, 0, 0))
        assertFalse(FolderRules.isRecordingFolder("Music/", 10, 0, 0))
        assertTrue(FolderRules.isRecordingFolder("KakaoTalk/Audio/", 4, 3, 0))
        assertTrue(FolderRules.isRecordingFolder("MyCalls/", 4, 0, 3))
        assertFalse(FolderRules.isRecordingFolder("Download/", 4, 0, 3))
        assertTrue(FolderRules.looksLikeRecorderName("통화 녹음 홍길동_241213_153012.m4a"))
        assertTrue(FolderRules.looksLikeRecorderName("음성 001.m4a"))
        assertFalse(FolderRules.looksLikeRecorderName("Song.mp3"))
    }

    @Test
    fun aggregatesRowsPerFolder() {
        val rows = listOf(
            AudioRow("Recordings/Call/", "통화 녹음 A_241213_153012.m4a", 100, 60_000, false),
            AudioRow("Recordings/Call/", "통화 녹음 B_241214_153012.m4a", 300, 30_000, false),
            AudioRow("Music/", "song.mp3", 200, 180_000, false),
        )
        val out = FolderScanner.aggregate(rows)
        assertEquals(listOf("Recordings/Call/", "Music/"), out.map { it.path })
        val call = out.first()
        assertEquals(2, call.count)
        assertEquals(300, call.latestAddedSec)
        assertEquals(90_000, call.totalDurationMs)
        assertTrue(call.isRecordingFolder)
        assertEquals("통화 녹음 B_241214_153012.m4a", call.recent.first().name)
        assertFalse(out[1].isRecordingFolder)
        assertEquals("Call", call.name)
        // configured defaults are listed even without files
        val all = FolderScanner.withConfigured(out, AppSettings())
        assertTrue(all.any { it.path == "Recordings/Voice Recorder/" && it.count == 0 })
    }

    @Test
    fun treeUriMapsToRelativePathOnlyForInternalStorage() {
        assertEquals("Recordings/Call/", FolderScanner.relativePathFromTree("com.android.externalstorage.documents", "primary:Recordings/Call"))
        assertNull(FolderScanner.relativePathFromTree("com.android.externalstorage.documents", "1A2B-3C4D:Recordings"))
        assertNull(FolderScanner.relativePathFromTree("com.google.android.apps.docs.storage", "primary:x"))
        assertNull(FolderScanner.relativePathFromTree("com.android.externalstorage.documents", "primary:"))
    }
}

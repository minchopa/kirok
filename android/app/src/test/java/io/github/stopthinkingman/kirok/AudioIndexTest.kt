package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.index.AudioClassifier
import io.github.stopthinkingman.kirok.data.index.AudioIndex
import io.github.stopthinkingman.kirok.data.index.AudioKind
import io.github.stopthinkingman.kirok.data.index.Existing
import io.github.stopthinkingman.kirok.data.index.IndexFilter
import io.github.stopthinkingman.kirok.data.index.IndexKind
import io.github.stopthinkingman.kirok.data.index.IndexPeriod
import io.github.stopthinkingman.kirok.data.index.IndexedAudio
import io.github.stopthinkingman.kirok.data.index.KnownIndex
import io.github.stopthinkingman.kirok.data.index.KnownRecording
import io.github.stopthinkingman.kirok.data.index.RawAudio
import io.github.stopthinkingman.kirok.data.index.SavedIndexFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** v3.1 §2.4–2.6: classifier table, filters, select-all target, persisted filter (N6, N8). */
class AudioIndexTest {
    private val zone = ZoneId.of("Asia/Seoul")
    private val now = 1_765_000_000_000L

    private fun raw(
        name: String, path: String?, mime: String? = "audio/mp4", isRecording: Boolean = false, ringtone: Boolean = false,
        notification: Boolean = false, alarm: Boolean = false, id: Long = 1, durationMs: Long = 60_000, addedSec: Long = now / 1000,
    ) = RawAudio("content://media/external/audio/media/$id", name, path, "external_primary", mime, 1000, durationMs, addedSec, addedSec,
        isRecording, ringtone, notification, alarm)

    private fun kind(r: RawAudio, watched: Boolean = false) = AudioClassifier.classify(r, watched)

    @Test fun rule1NonAudioAndToneFormatsAreNotListed() {
        assertNull(kind(raw("a.txt", "Recordings/", mime = "text/plain")))
        assertNull(kind(raw("a.m4a", "Recordings/", mime = null)))
        assertNull(kind(raw("song.mid", "Recordings/", mime = "audio/midi")))
        assertNull(kind(raw("tone.mid", "Recordings/", mime = "audio/mp4")))
        assertNull(kind(raw("tone.imy", "Recordings/", mime = "audio/x-imy")))
        assertNull(kind(raw("x.rtttl", "Recordings/", mime = "audio/x-rtttl")))
        assertEquals(AudioKind.VOICE, kind(raw("a.ogg", "Recordings/", mime = "application/ogg")))
    }

    @Test fun rule2RingtoneNotificationAlarmFlagsAreOther() {
        // Even with IS_RECORDING and a recorder name in a recordings folder.
        assertEquals(AudioKind.OTHER, kind(raw("음성 001.m4a", "Recordings/Voice Recorder/", isRecording = true, ringtone = true)))
        assertEquals(AudioKind.OTHER, kind(raw("a.m4a", "Recordings/", notification = true)))
        assertEquals(AudioKind.OTHER, kind(raw("a.m4a", "Recordings/", alarm = true)))
    }

    @Test fun rule3NonRecordingRootsAreOtherUnlessFlaggedOrWatched() {
        // A recorder-looking name in Download is still other audio (rule 3 before rule 4).
        assertEquals(AudioKind.OTHER, kind(raw("Voice 001.m4a", "Download/")))
        assertEquals(AudioKind.OTHER, kind(raw("Voice 01.mp3", "Music/")))
        assertEquals(AudioKind.OTHER, kind(raw("통화 녹음 홍길동_241213_153012.m4a", "Download/")))
        // Music folder with IS_RECORDING=1 → recording.
        assertEquals(AudioKind.VOICE, kind(raw("memo.m4a", "Music/", isRecording = true)))
        // A folder the user registered as a watch folder → recording.
        assertEquals(AudioKind.VOICE, kind(raw("memo.m4a", "Documents/Rec/"), watched = true))
    }

    @Test fun rule4And5RecordingsAndCalls() {
        assertEquals(AudioKind.VOICE, kind(raw("음성 001.m4a", "Recordings/Voice Recorder/", isRecording = true)))
        assertEquals(AudioKind.CALL, kind(raw("통화 녹음 홍길동_241213_153012.m4a", "Recordings/Call/")))
        // The call folder alone makes it a call (path-aware parsing).
        assertEquals(AudioKind.CALL, kind(raw("something.m4a", "Recordings/Call/")))
        // Name only (outside excluded roots): a recorder name counts.
        assertEquals(AudioKind.VOICE, kind(raw("Voice 007.m4a", "KakaoTalk/")))
        assertEquals(AudioKind.CALL, kind(raw("Call recording Kim_241213_153012.m4a", "Phone/")))
    }

    @Test fun rule6UnclearIsOther() {
        assertEquals(AudioKind.OTHER, kind(raw("track01.mp3", "KakaoTalk/")))
        assertEquals(AudioKind.OTHER, kind(raw("audio.m4a", null)))
        assertEquals(AudioKind.OTHER, kind(raw("Voice memo final.m4a", "Telegram/")))
    }

    private fun item(
        uri: String, name: String = "음성 001.m4a", path: String = "Recordings/Voice Recorder/", kind: AudioKind = AudioKind.VOICE,
        durationMs: Long = 60_000, timeMs: Long = now, existing: Existing? = null,
    ) = IndexedAudio(uri, name, path, "external_primary", "audio/mp4", 1000, durationMs, timeMs, null, null, kind, existing, existing?.let { 9L })

    @Test fun periodBoundaryIncludesTheSameSecond() {
        val f = IndexFilter(period = IndexPeriod.D7, minSec = 0)
        val start = now - 7 * 86_400_000L
        assertTrue(f.matches(item("a", timeMs = start), now, zone))
        assertFalse(f.matches(item("b", timeMs = start - 1), now, zone))
        val since = IndexFilter(period = IndexPeriod.SINCE, sinceDate = LocalDate.of(2025, 12, 1), minSec = 0)
        val midnight = LocalDate.of(2025, 12, 1).atStartOfDay(zone).toInstant().toEpochMilli()
        assertTrue(since.matches(item("c", timeMs = midnight), now, zone))
        assertFalse(since.matches(item("d", timeMs = midnight - 1000), now, zone))
        assertTrue(IndexFilter(period = IndexPeriod.ALL).matches(item("e", timeMs = 0), now, zone))
    }

    @Test fun displayTimePrefersTheFileNameTime() {
        val a = IndexedAudio("u", "n", "p/", null, "audio/mp4", 1, 60_000, dateAddedMs = 3, modifiedMs = 2, nameTimeMs = 1, kind = AudioKind.CALL)
        assertEquals(1L, a.displayTimeMs)
        assertEquals(2L, a.copy(nameTimeMs = null).displayTimeMs)
        assertEquals(3L, a.copy(nameTimeMs = null, modifiedMs = null).displayTimeMs)
    }

    @Test fun keywordIsAndCaseInsensitive() {
        val f = IndexFilter(period = IndexPeriod.ALL, keyword = "  hong  MEET ")
        assertTrue(f.matches(item("a", name = "Meeting with Hong.m4a"), now, zone))
        assertFalse(f.matches(item("b", name = "Meeting.m4a"), now, zone))
    }

    @Test fun lengthFilterAndUnknownLengthHiddenByDefault() {
        val def = IndexFilter(period = IndexPeriod.ALL)
        assertFalse(def.matches(item("zero", durationMs = 0), now, zone))
        assertFalse(def.matches(item("short", durationMs = 9_999), now, zone))
        assertTrue(def.matches(item("ten", durationMs = 10_000), now, zone))
        assertTrue(def.copy(minSec = 0).matches(item("zero", durationMs = 0), now, zone))
        assertFalse(def.copy(maxMin = 1).matches(item("long", durationMs = 61_000), now, zone))
    }

    @Test fun kindOtherAndExistingFilters() {
        val f = IndexFilter(period = IndexPeriod.ALL)
        val other = item("o", kind = AudioKind.OTHER)
        assertFalse(f.matches(other, now, zone))
        assertTrue(f.copy(includeOther = true).matches(other, now, zone))
        assertFalse(f.copy(kind = IndexKind.CALL).matches(item("v"), now, zone))
        assertTrue(f.copy(kind = IndexKind.CALL).matches(item("c", kind = AudioKind.CALL), now, zone))
        assertFalse(f.matches(item("l", existing = Existing.LIVE), now, zone))
        assertTrue(f.copy(hideExisting = false).matches(item("l", existing = Existing.LIVE), now, zone))
        assertTrue(f.matches(item("d", existing = Existing.DELETED), now, zone))
        val (main, others) = f.copy(includeOther = true).apply(listOf(item("v"), other), now, zone)
        assertEquals(listOf("v"), main.map { it.uri })
        assertEquals(listOf("o"), others.map { it.uri })
    }

    @Test fun selectAllTakesOnlyNewRecordingsWithALength() {
        val visible = listOf(
            item("new"), item("call", kind = AudioKind.CALL), item("other", kind = AudioKind.OTHER),
            item("live", existing = Existing.LIVE), item("deleted", existing = Existing.DELETED), item("nolen", durationMs = 0),
        )
        assertEquals(setOf("new", "call"), AudioIndex.selectAll(visible))
        // Other audio and deleted ones can still be ticked one by one; a live one opens instead.
        assertTrue(AudioIndex.checkable(visible[2]))
        assertTrue(AudioIndex.checkable(visible[4]))
        assertFalse(AudioIndex.checkable(visible[3]))
        assertTrue(AudioIndex.canTake(200))
        assertFalse(AudioIndex.canTake(201))
        assertFalse(AudioIndex.canTake(0))
    }

    @Test fun buildMatchesDbByUriThenLocationAndSortsNewestFirst() {
        val known = KnownIndex(listOf(
            KnownRecording(5, "content://media/external/audio/media/1", null, null, "x", 1, deleted = false),
            KnownRecording(6, "content://other/2", null, "Recordings/Voice Recorder/", "음성 002.m4a", 1000, deleted = true),
        ))
        val rows = listOf(
            raw("음성 001.m4a", "Recordings/Voice Recorder/", id = 1, addedSec = 100),
            raw("음성 002.m4a", "Recordings/Voice Recorder/", id = 2, addedSec = 300),
            raw("음성 003.m4a", "Recordings/Voice Recorder/", id = 3, addedSec = 200),
            raw("ring.mid", "Ringtones/", mime = "audio/midi", id = 4),
        )
        val out = AudioIndex.build(rows, known, emptyList(), emptyList(), zone)
        assertEquals(listOf("음성 002.m4a", "음성 003.m4a", "음성 001.m4a"), out.map { it.displayName })
        assertEquals(Existing.DELETED, out[0].existing)
        assertEquals(6L, out[0].existingId)
        assertNull(out[1].existing)
        assertEquals(Existing.LIVE, out[2].existing)
        assertEquals(0 to 1, AudioIndex.offerCount(out))
    }

    @Test fun watchFolderMakesItARecording() {
        val out = AudioIndex.build(listOf(raw("memo.m4a", "Documents/Rec/")), KnownIndex(emptyList()), listOf("Documents/Rec/"), emptyList(), zone)
        assertEquals(AudioKind.VOICE, out.single().kind)
        val excluded = AudioIndex.build(listOf(raw("memo.m4a", "Documents/Rec/Old/")), KnownIndex(emptyList()), listOf("Documents/Rec/"), listOf("Documents/Rec/Old/"), zone)
        assertEquals(AudioKind.OTHER, excluded.single().kind)
    }

    @Test fun savedFilterKeepsOnlyPeriodLengthKind() {
        val f = IndexFilter(folders = setOf("Recordings/Secret/"), period = IndexPeriod.SINCE, sinceDate = LocalDate.of(2025, 1, 2),
            minSec = 30, maxMin = 90, keyword = "홍길동", kind = IndexKind.CALL, includeOther = true, hideExisting = false)
        val json = f.saved().encode()
        assertFalse(json.contains("홍길동"))
        assertFalse(json.contains("Secret"))
        val back = SavedIndexFilter.decode(json)
        assertEquals(IndexFilter(period = IndexPeriod.SINCE, sinceDate = LocalDate.of(2025, 1, 2), minSec = 30, maxMin = 90, kind = IndexKind.CALL), back)
        // Defaults (§6 #7) when nothing or garbage is stored.
        assertEquals(IndexFilter(), SavedIndexFilter.decode(null))
        assertEquals(IndexFilter(minSec = 5), SavedIndexFilter.decode("{not json", defaultMinSec = 5))
        assertEquals(IndexPeriod.D30, IndexFilter().period)
        assertTrue(IndexFilter().hideExisting)
        assertFalse(IndexFilter().includeOther)
    }
}

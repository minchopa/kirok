package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.playback.PlaybackRules
import io.github.stopthinkingman.kirok.playback.PlaybackRules.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRulesTest {
    private val unset = Long.MIN_VALUE + 1 // Media3 C.TIME_UNSET

    @Test fun skipBackClampsAtZero() {
        assertEquals(0L, PlaybackRules.skipTarget(3_000, -PlaybackRules.SKIP_MS, 60_000))
        assertEquals(0L, PlaybackRules.skipTarget(10_000, -PlaybackRules.SKIP_MS, 60_000))
        assertEquals(5_000L, PlaybackRules.skipTarget(15_000, -PlaybackRules.SKIP_MS, 60_000))
        assertEquals(0L, PlaybackRules.skipTarget(-50, -PlaybackRules.SKIP_MS, 60_000))
    }

    @Test fun skipForwardClampsAtDuration() {
        assertEquals(60_000L, PlaybackRules.skipTarget(55_000, PlaybackRules.SKIP_MS, 60_000))
        assertEquals(60_000L, PlaybackRules.skipTarget(50_000, PlaybackRules.SKIP_MS, 60_000))
        assertEquals(20_000L, PlaybackRules.skipTarget(10_000, PlaybackRules.SKIP_MS, 60_000))
    }

    @Test fun unknownDurationOnlyClampsAtZero() {
        assertEquals(1_010_000L, PlaybackRules.skipTarget(1_000_000, PlaybackRules.SKIP_MS, 0))
        assertEquals(0L, PlaybackRules.knownDuration(unset))
        assertEquals(42_000L, PlaybackRules.knownDuration(unset, fallbackMs = 42_000))
        assertEquals(30_000L, PlaybackRules.knownDuration(30_000, fallbackMs = 42_000))
    }

    @Test fun progressStaysInRange() {
        assertEquals(0f, PlaybackRules.progress(5_000, 0), 0f)
        assertEquals(0.5f, PlaybackRules.progress(5_000, 10_000), 0.0001f)
        assertEquals(1f, PlaybackRules.progress(15_000, 10_000), 0f)
        assertEquals(0f, PlaybackRules.progress(-1, 10_000), 0f)
    }

    @Test fun subtitlePrefersCallPartnerThenSpeakers() {
        assertEquals("김민수 · 12월 3일 09:10", PlaybackRules.subtitle("김민수", listOf("나", "상대"), "12월 3일 09:10"))
        assertEquals("나, 박팀장 · 12월 3일 09:10", PlaybackRules.subtitle(" ", listOf("나", "박팀장", "나"), "12월 3일 09:10"))
        assertEquals("A, B 외 2명 · 어제", PlaybackRules.subtitle(null, listOf("A", "B", "C", "D"), "어제"))
        assertEquals("12월 3일 09:10", PlaybackRules.subtitle(null, emptyList(), "12월 3일 09:10"))
        assertEquals("", PlaybackRules.subtitle(null, emptyList(), null))
    }

    @Test fun stopWithoutErrorClosesSessionErrorsAndPauseKeepIt() {
        // Notification swipe / STOP key / close button → idle, no error.
        assertEquals(Lifecycle.CLOSE, PlaybackRules.afterStateChange(becameIdle = true, hasError = false))
        // Load error: keep the session so the user sees it and can retry.
        assertEquals(Lifecycle.KEEP, PlaybackRules.afterStateChange(becameIdle = true, hasError = true))
        // Ready (paused, also after audio focus loss or headphones unplugged), buffering, ended.
        assertEquals(Lifecycle.KEEP, PlaybackRules.afterStateChange(becameIdle = false, hasError = false))
    }

    @Test fun focusLossAndNoisyShowPausedAndToggleCorrectly() {
        // Playing normally.
        assertTrue(PlaybackRules.isPlayingUi(playWhenReady = true, suppressed = false, ended = false, idle = false))
        assertEquals(PlaybackRules.Toggle.PAUSE, PlaybackRules.toggle(playWhenReady = true, ended = false, idle = false))
        // Transient focus loss (call, navigation prompt): ExoPlayer keeps playWhenReady but suppresses output.
        assertFalse(PlaybackRules.isPlayingUi(playWhenReady = true, suppressed = true, ended = false, idle = false))
        // Tapping then cancels the pending auto-resume rather than a no-op play().
        assertEquals(PlaybackRules.Toggle.PAUSE, PlaybackRules.toggle(playWhenReady = true, ended = false, idle = false))
        // Permanent focus loss or headphones unplugged (becoming noisy): ExoPlayer clears playWhenReady.
        assertFalse(PlaybackRules.isPlayingUi(playWhenReady = false, suppressed = false, ended = false, idle = false))
        assertEquals(PlaybackRules.Toggle.PLAY, PlaybackRules.toggle(playWhenReady = false, ended = false, idle = false))
        // Ended or stopped: shows paused, tap replays.
        assertFalse(PlaybackRules.isPlayingUi(playWhenReady = true, suppressed = false, ended = true, idle = false))
        assertEquals(PlaybackRules.Toggle.PLAY, PlaybackRules.toggle(playWhenReady = true, ended = true, idle = false))
        assertEquals(PlaybackRules.Toggle.PLAY, PlaybackRules.toggle(playWhenReady = true, ended = false, idle = true))
    }

    @Test fun taskRemovalKeepsPlayingButEndsPausedSession() {
        // Note: some launchers force-stop the whole app on a recents swipe regardless (device policy).
        assertEquals(Lifecycle.KEEP, PlaybackRules.onTaskRemoved(playing = true))
        assertEquals(Lifecycle.CLOSE, PlaybackRules.onTaskRemoved(playing = false))
    }

    @Test fun miniPlayerVisibility() {
        assertFalse(PlaybackRules.showMiniPlayer(null, "home", null))
        assertTrue(PlaybackRules.showMiniPlayer(7, "home", null))
        assertTrue(PlaybackRules.showMiniPlayer(7, "settings/{section}", null))
        assertFalse(PlaybackRules.showMiniPlayer(7, "recorder", null))
        assertFalse(PlaybackRules.showMiniPlayer(7, "detail/{id}?t={t}", 7))
        assertTrue(PlaybackRules.showMiniPlayer(7, "detail/{id}?t={t}", 8))
        assertTrue(PlaybackRules.showMiniPlayer(7, null, null))
    }
}

package io.github.stopthinkingman.kirok.playback

/**
 * Pure playback decisions shared by the media session service, the app-wide controller and the UI.
 * Kept free of Android/Media3 types so they run as plain JVM unit tests.
 */
object PlaybackRules {
    /** Notification and mini player skip step. */
    const val SKIP_MS = 10_000L

    /** Media3 reports an unknown duration as C.TIME_UNSET (Long.MIN_VALUE + 1); treat anything ≤ 0 as unknown. */
    fun knownDuration(durationMs: Long, fallbackMs: Long = 0): Long = when {
        durationMs > 0 -> durationMs
        fallbackMs > 0 -> fallbackMs
        else -> 0
    }

    /**
     * Target of a relative skip: never before 0, and never past the end when the duration is known
     * (an unknown duration only clamps at 0).
     */
    fun skipTarget(positionMs: Long, deltaMs: Long, durationMs: Long): Long {
        val target = (positionMs.coerceAtLeast(0) + deltaMs).coerceAtLeast(0)
        return if (durationMs > 0) target.coerceAtMost(durationMs) else target
    }

    /** Fraction for a progress bar, 0..1 (0 while the duration is unknown). */
    fun progress(positionMs: Long, durationMs: Long): Float =
        if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    /** Notification / lock screen subtitle: who (call partner or speakers) · when. */
    fun subtitle(counterpart: String?, speakers: List<String>, dateLabel: String?): String {
        val who = counterpart?.trim()?.takeIf { it.isNotEmpty() }
            ?: speakers.map { it.trim() }.filter { it.isNotEmpty() }.distinct().let { names ->
                when {
                    names.isEmpty() -> null
                    names.size <= 2 -> names.joinToString(", ")
                    else -> names.take(2).joinToString(", ") + " 외 ${names.size - 2}명"
                }
            }
        return listOfNotNull(who, dateLabel?.takeIf { it.isNotBlank() }).joinToString(" · ")
    }

    /**
     * "Playing" as the UI shows it. ExoPlayer keeps playWhenReady=true while a transient audio focus loss
     * (call, navigation prompt) suppresses output, and clears playWhenReady on a permanent focus loss or when
     * headphones are unplugged (becoming noisy). Only audible playback counts as playing.
     */
    fun isPlayingUi(playWhenReady: Boolean, suppressed: Boolean, ended: Boolean, idle: Boolean): Boolean =
        playWhenReady && !suppressed && !ended && !idle

    enum class Toggle { PLAY, PAUSE }

    /**
     * Play/pause button. While focus is lost transiently the player would resume on its own; tapping then
     * cancels that pending resume (pause) instead of a no-op play(). Ended or idle replays.
     */
    fun toggle(playWhenReady: Boolean, ended: Boolean, idle: Boolean): Toggle =
        if (playWhenReady && !ended && !idle) Toggle.PAUSE else Toggle.PLAY

    /** What the session should do once the player is stopped, ended or loses its item. */
    enum class Lifecycle { KEEP, CLOSE }

    /**
     * Called when the player's state changes (not on item changes: a freshly set item is idle until it is
     * prepared). Entering idle without an error means a stop (notification swipe, media STOP key, the close
     * button): the service clears its item and stops itself, and the app drops its controller so nothing
     * leaks. A load error and a normal "ended" keep the session so the user can retry or replay.
     */
    fun afterStateChange(becameIdle: Boolean, hasError: Boolean): Lifecycle =
        if (becameIdle && !hasError) Lifecycle.CLOSE else Lifecycle.KEEP

    /** Swiping the app from recents: keep playing music-style, but end a paused session. */
    fun onTaskRemoved(playing: Boolean): Lifecycle = if (playing) Lifecycle.KEEP else Lifecycle.CLOSE

    fun mayConnect(
        ownUid: Boolean,
        privilegedUid: Boolean,
        packageMatchesUid: Boolean,
        trusted: Boolean,
        mediaNotification: Boolean,
        automotive: Boolean,
        autoCompanion: Boolean,
    ): Boolean = ownUid || privilegedUid ||
        (packageMatchesUid && (trusted || mediaNotification || automotive || autoCompanion))

    /**
     * In-app now playing bar: shown while something is loaded, except on screens that already
     * have the full player for that recording (its detail) or that own the microphone (recorder).
     */
    fun showMiniPlayer(nowPlayingId: Long?, route: String?, detailId: Long?): Boolean = when {
        nowPlayingId == null -> false
        route == null -> true
        route.startsWith("recorder") -> false
        route.startsWith("detail") -> detailId != nowPlayingId
        else -> true
    }
}

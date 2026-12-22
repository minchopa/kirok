package io.github.stopthinkingman.kirok.playback

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/** What a screen asks to play. */
data class PlaybackItem(
    val recordingId: Long,
    val uri: String,
    val title: String,
    val subtitle: String,
    val durationHintMs: Long,
)

/** The loaded recording, as the app and the mini player see it. */
data class NowPlaying(
    val recordingId: Long,
    val title: String,
    val subtitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val speed: Float,
)

/**
 * App-wide handle on [PlaybackService] through a Media3 MediaController. Main thread only.
 *
 * It connects lazily on the first play (so the service never starts just because the app opened) and
 * drops the connection when the session ends (close button, notification swipe, task removal while
 * paused), which lets the service be destroyed instead of lingering as a bound service.
 */
class PlaybackController(private val appContext: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<NowPlaying?>(null)
    val state: StateFlow<NowPlaying?> = _state.asStateFlow()

    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pending = mutableListOf<(MediaController) -> Unit>()
    private var current: PlaybackItem? = null
    private var ticker: Job? = null
    private val artwork: ByteArray? by lazy { appIconPng() }

    /** POST_NOTIFICATIONS is asked at most once per process from the player (onboarding asks first). */
    var notificationAsked = false

    /** Load [item] if it is not the current recording, optionally seek, then play. */
    fun play(item: PlaybackItem, startMs: Long? = null) = withController { c ->
        if (current?.recordingId != item.recordingId || c.mediaItemCount == 0) {
            current = item
            c.setMediaItem(mediaItem(item), startMs ?: 0L)
            c.prepare()
        } else {
            if (c.playbackState == Player.STATE_ENDED && startMs == null) c.seekTo(0)
            if (startMs != null) c.seekTo(startMs.coerceAtLeast(0))
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
        }
        c.play()
        publish()
    }

    /** Play/pause for the mini player and the detail bar (see [PlaybackRules.toggle]). */
    fun toggle(item: PlaybackItem? = null) {
        val c = controller
        val target = item ?: current ?: return
        if (c == null || current?.recordingId != target.recordingId || c.mediaItemCount == 0) { play(target); return }
        val ended = c.playbackState == Player.STATE_ENDED
        val idle = c.playbackState == Player.STATE_IDLE
        when (PlaybackRules.toggle(c.playWhenReady, ended, idle)) {
            PlaybackRules.Toggle.PAUSE -> { c.pause(); publish() }
            PlaybackRules.Toggle.PLAY -> play(target)
        }
    }

    fun pause() { controller?.let { it.pause(); publish() } }

    fun seekTo(ms: Long) { controller?.let { it.seekTo(ms.coerceAtLeast(0)); publish() } }

    fun skip(deltaMs: Long) {
        val c = controller ?: return
        c.seekTo(PlaybackRules.skipTarget(c.currentPosition, deltaMs, PlaybackRules.knownDuration(c.duration, current?.durationHintMs ?: 0)))
        publish()
    }

    fun setSpeed(speed: Float) {
        // Right after the first play() the controller is still connecting: queue it behind that play.
        if (controller != null || future != null) withController { it.setPlaybackSpeed(speed); publish() }
    }

    /** Stop, clear the notification and let the service end. */
    fun close() {
        val c = controller ?: return
        c.sendCustomCommand(SessionCommand(PlaybackService.CMD_CLOSE, Bundle.EMPTY), Bundle.EMPTY)
        disconnect()
    }

    /** The recording was deleted (or its file is gone): stop if it is the one playing. */
    fun closeIf(recordingIds: Collection<Long>) {
        if (current?.recordingId in recordingIds) close()
    }

    private fun withController(block: (MediaController) -> Unit) {
        controller?.let { block(it); return }
        pending += block
        if (future != null) return
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val f = MediaController.Builder(appContext, token)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) = disconnect()
            })
            .buildAsync()
        future = f
        f.addListener({
            val c = runCatching { f.get() }.getOrNull()
            if (c == null || future !== f) { pending.clear(); future = null; return@addListener }
            controller = c
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (player.mediaItemCount == 0) disconnect() else publish()
                }
            })
            val queued = pending.toList()
            pending.clear()
            queued.forEach { it(c) }
            startTicker()
        }, ContextCompat.getMainExecutor(appContext))
    }

    private fun disconnect() {
        ticker?.cancel(); ticker = null
        val f = future
        future = null
        controller = null
        current = null
        pending.clear()
        _state.value = null
        f?.let { MediaController.releaseFuture(it) }
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                publish()
                delay(if (controller?.isPlaying == true) 250 else 1000)
            }
        }
    }

    private fun publish() {
        val c = controller ?: return
        val item = current
        val id = c.currentMediaItem?.mediaId?.toLongOrNull()
        if (item == null || id != item.recordingId) { _state.value = null; return }
        _state.value = NowPlaying(
            recordingId = id,
            title = item.title,
            subtitle = item.subtitle,
            positionMs = c.currentPosition.coerceAtLeast(0),
            durationMs = PlaybackRules.knownDuration(c.duration, item.durationHintMs),
            playing = PlaybackRules.isPlayingUi(
                playWhenReady = c.playWhenReady,
                suppressed = c.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
                ended = c.playbackState == Player.STATE_ENDED,
                idle = c.playbackState == Player.STATE_IDLE,
            ),
            speed = c.playbackParameters.speed,
        )
    }

    private fun mediaItem(item: PlaybackItem): MediaItem {
        val uri = Uri.parse(item.uri)
        val meta = MediaMetadata.Builder()
            .setTitle(item.title)
            .setDisplayTitle(item.title)
            .setArtist(item.subtitle)
            .setSubtitle(item.subtitle)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .apply { artwork?.let { setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) } }
            .build()
        return MediaItem.Builder()
            .setMediaId(item.recordingId.toString())
            .setUri(uri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .setMediaMetadata(meta)
            .build()
    }

    private fun appIconPng(): ByteArray? = runCatching {
        val icon = appContext.packageManager.getApplicationIcon(appContext.applicationInfo)
        val bmp = icon.toBitmap(ARTWORK_PX, ARTWORK_PX, Bitmap.Config.ARGB_8888)
        ByteArrayOutputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out); out.toByteArray() }
    }.getOrNull()

    private companion object {
        const val ARTWORK_PX = 256
    }
}

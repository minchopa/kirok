@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package io.github.stopthinkingman.kirok.playback

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.view.KeyEvent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.stopthinkingman.kirok.MainActivity
import io.github.stopthinkingman.kirok.R
import io.github.stopthinkingman.kirok.worker.Notifications

/**
 * Recording playback that behaves like a music app: one ExoPlayer owned by a MediaSessionService, so
 * playback keeps going with the screen off or in another app, and the system shows the media
 * notification, lock screen and output-switcher controls (Bluetooth / headset keys via the session).
 *
 * - Audio focus: ExoPlayer requests it (AudioFocusRequest, usage MEDIA, content SPEECH) and pauses on
 *   loss; speech pauses rather than ducks.
 * - ACTION_AUDIO_BECOMING_NOISY (headphones unplugged): ExoPlayer pauses.
 * - Notification buttons: 10 s back · play/pause · 10 s forward · close (prev/next are not offered).
 * - Close, a notification swipe while paused (media STOP), or removing the task while paused ends the
 *   session: the item is cleared and the service stops itself ([PlaybackRules.afterStateChange]).
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(PlaybackRules.SKIP_MS)
            .setSeekForwardIncrementMs(PlaybackRules.SKIP_MS)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                val lifecycle = PlaybackRules.afterStateChange(becameIdle = state == Player.STATE_IDLE, hasError = player.playerError != null)
                if (lifecycle == PlaybackRules.Lifecycle.CLOSE) close(player)
            }
            // Keep the notification tap target on the recording that is actually loaded.
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                session?.setSessionActivity(openApp(mediaItem?.mediaId?.toLongOrNull()))
            }
        })
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_ID)
                .setChannelName(R.string.playback_channel)
                .setNotificationId(NOTIFICATION_ID)
                .build()
                .also { it.setSmallIcon(R.drawable.ic_play) },
        )
        session = MediaSession.Builder(this, player)
            .setId("kirok-playback")
            .setCallback(Callback())
            .setCustomLayout(buttons())
            .setSessionActivity(openApp(null))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player ?: return stopSelf()
        if (PlaybackRules.onTaskRemoved(player.isPlaying) == PlaybackRules.Lifecycle.CLOSE) close(player)
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    private var closing = false

    private fun close(player: Player) {
        if (closing) return
        closing = true
        player.stop()
        player.clearMediaItems()
        // App controllers see the empty timeline and disconnect; with no binding left the service is destroyed.
        stopSelf()
        closing = false
    }

    private fun openApp(recordingId: Long?): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (recordingId != null) intent.putExtra(Notifications.EXTRA_RECORDING_ID, recordingId)
        return PendingIntent.getActivity(this, REQUEST_OPEN, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun buttons(): List<CommandButton> = listOf(
        CommandButton.Builder(CommandButton.ICON_SKIP_BACK_10)
            .setDisplayName(getString(R.string.playback_back10))
            .setSessionCommand(SessionCommand(CMD_BACK, Bundle.EMPTY))
            .build(),
        CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_10)
            .setDisplayName(getString(R.string.playback_fwd10))
            .setSessionCommand(SessionCommand(CMD_FORWARD, Bundle.EMPTY))
            .build(),
        CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setCustomIconResId(R.drawable.ic_close)
            .setDisplayName(getString(R.string.playback_close))
            .setSessionCommand(SessionCommand(CMD_CLOSE, Bundle.EMPTY))
            .build(),
    )

    private inner class Callback : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val ownUid = controller.uid == Process.myUid()
            val privilegedUid = hasMediaControlPermission(controller.uid)
            val packageMatchesUid = packageOwnedByUid(controller)
            if (!PlaybackRules.mayConnect(
                    ownUid = ownUid,
                    privilegedUid = privilegedUid,
                    packageMatchesUid = packageMatchesUid,
                    trusted = controller.isTrusted,
                    mediaNotification = session.isMediaNotificationController(controller),
                    automotive = session.isAutomotiveController(controller),
                    autoCompanion = session.isAutoCompanionController(controller),
                )
            ) {
                return MediaSession.ConnectionResult.reject()
            }
            val own = controller.packageName == packageName
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(CMD_BACK, Bundle.EMPTY))
                .add(SessionCommand(CMD_FORWARD, Bundle.EMPTY))
                .add(SessionCommand(CMD_CLOSE, Bundle.EMPTY))
                .build()
            val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                // One recording at a time: prev/next slots go to the ±10 s buttons instead.
                .removeAll(
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                )
                .apply {
                    // Only this app's own controller may load a file; system UI and other apps only control it.
                    if (!own || session.isMediaNotificationController(controller)) {
                        removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)
                    }
                }
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setAvailablePlayerCommands(playerCommands)
                .setCustomLayout(buttons())
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle,
        ): ListenableFuture<SessionResult> {
            val p = session.player
            when (customCommand.customAction) {
                CMD_BACK -> p.seekTo(PlaybackRules.skipTarget(p.currentPosition, -PlaybackRules.SKIP_MS, PlaybackRules.knownDuration(p.duration)))
                CMD_FORWARD -> p.seekTo(PlaybackRules.skipTarget(p.currentPosition, PlaybackRules.SKIP_MS, PlaybackRules.knownDuration(p.duration)))
                CMD_CLOSE -> close(p)
                else -> return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** Headset / car "next" and "previous" keys skip 10 s (there is no next recording). */
        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val key = androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                ?: return false
            val delta = when (key.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> PlaybackRules.SKIP_MS
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> -PlaybackRules.SKIP_MS
                else -> return false
            }
            if (key.action == KeyEvent.ACTION_DOWN) {
                val p = session.player
                p.seekTo(PlaybackRules.skipTarget(p.currentPosition, delta, PlaybackRules.knownDuration(p.duration)))
            }
            return true
        }

        /** Controllers do not carry the file URI across the session boundary; restore it from request metadata. */
        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            if (controller.packageName != packageName) return Futures.immediateFailedFuture(UnsupportedOperationException())
            val resolved = mediaItems.map { item ->
                val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri
                if (uri == null) item else item.buildUpon().setUri(uri).build()
            }.toMutableList()
            return Futures.immediateFuture(resolved)
        }
    }

    private fun hasMediaControlPermission(uid: Int): Boolean {
        if (uid < 0) return false
        return checkPermission(Manifest.permission.MEDIA_CONTENT_CONTROL, -1, uid) == PackageManager.PERMISSION_GRANTED ||
            checkPermission(STATUS_BAR_SERVICE, -1, uid) == PackageManager.PERMISSION_GRANTED
    }

    private fun packageOwnedByUid(controller: MediaSession.ControllerInfo): Boolean {
        val uid = controller.uid
        if (uid < 0) return false
        return runCatching {
            packageManager.getPackagesForUid(uid)?.contains(controller.packageName) == true
        }.getOrDefault(false)
    }

    companion object {
        const val CHANNEL_ID = "playback"
        const val NOTIFICATION_ID = 4100
        private const val REQUEST_OPEN = 4101
        private const val STATUS_BAR_SERVICE = "android.permission.STATUS_BAR_SERVICE"
        const val CMD_BACK = "kirok.back10"
        const val CMD_FORWARD = "kirok.fwd10"
        const val CMD_CLOSE = "kirok.close"
    }
}

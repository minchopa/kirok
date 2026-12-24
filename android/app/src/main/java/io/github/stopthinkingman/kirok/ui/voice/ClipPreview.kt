package io.github.stopthinkingman.kirok.ui.voice

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.grouped

/** Throwaway preview player (not the app's media session): takes audio focus, so other playback pauses. */
class ClipPreview internal constructor(internal val player: ExoPlayer) {
    /** What plays now. */
    var playing by mutableStateOf<String?>(null)
        internal set

    fun toggle(key: String, uri: String, startMs: Long, endMs: Long) {
        if (playing == key) { stop(); return }
        player.setMediaItem(
            MediaItem.Builder().setUri(Uri.parse(uri)).setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs).setEndPositionMs(endMs).build(),
            ).build(),
        )
        player.prepare()
        player.play()
        playing = key
    }

    fun stop() { player.stop(); playing = null }
}

@Composable
fun rememberClipPreview(): ClipPreview {
    val context = LocalContext.current
    val preview = remember {
        ClipPreview(ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
        })
    }
    DisposableEffect(preview) {
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) preview.playing = null }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { preview.playing = null }
        }
        preview.player.addListener(l)
        onDispose { preview.player.removeListener(l); preview.player.release() }
    }
    return preview
}

/** Round ▶ / ⏸ in front of a speaker. */
@Composable
fun ClipButton(playing: Boolean, label: String, onClick: () -> Unit) {
    val g = Gt.colors.grouped
    Box(
        Modifier.size(44.dp).clip(GtShapes.full).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(30.dp).clip(GtShapes.full).background(g.link.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            GtIcon(if (playing) GtIcons.pause else GtIcons.play, null, tint = g.link, size = 18.dp)
        }
    }
}

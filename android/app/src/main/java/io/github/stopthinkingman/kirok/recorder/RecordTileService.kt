package io.github.stopthinkingman.kirok.recorder

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What a tap of the quick settings tile does. */
internal object RecordTile {
    enum class Tap {
        START, STOP,
        /** The app has to ask something first: consent, the notice before the first recording, the microphone. */
        OPEN_APP,
        /** Being saved: nothing to start or stop yet. */
        NOTHING,
    }

    fun tap(running: Boolean, status: RecorderService.Status, introduced: Boolean, microphone: Boolean): Tap = when {
        running -> if (status == RecorderService.Status.SAVING) Tap.NOTHING else Tap.STOP
        !introduced || !microphone -> Tap.OPEN_APP
        else -> Tap.START
    }
}

/**
 * The quick settings tile "녹음". It is lit while [RecorderService.running]. A microphone service may only be started
 * from something on the screen, so a tap goes through [RecordTileActivity].
 */
class RecordTileService : TileService() {
    private var watching: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        watching?.cancel()
        // Posted, not immediate: the service sets `running` right after some of the states it publishes.
        watching = CoroutineScope(Dispatchers.Main).launch { RecorderService.state.collect { show() } }
    }

    override fun onStopListening() {
        watching?.cancel()
        watching = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun(::open) else open()
    }

    private fun show() {
        val tile = qsTile ?: return
        val on = RecorderService.running
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (on) "녹음 중" else null
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open() {
        val intent = Intent(this, RecordTileActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent) // Android 13 has no other one.
        }
    }
}

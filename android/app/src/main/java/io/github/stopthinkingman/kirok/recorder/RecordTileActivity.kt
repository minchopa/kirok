package io.github.stopthinkingman.kirok.recorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import io.github.stopthinkingman.kirok.MainActivity
import io.github.stopthinkingman.kirok.graph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Nothing to see: it is on the screen only as long as the recorder needs to start from a visible activity, or to send
 * the stop, and then goes away.
 */
class RecordTileActivity : ComponentActivity() {
    private var tapped = false

    override fun onResume() {
        super.onResume()
        if (tapped) return
        tapped = true
        lifecycleScope.launch {
            try {
                act()
            } finally {
                finish()
            }
        }
    }

    private suspend fun act() {
        val s = runCatching { graph.settings.current() }.getOrNull()
        val introduced = s != null && s.onboardingDone && s.consentGiven && s.recorderNoticeShown
        val microphone = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        when (RecordTile.tap(RecorderService.running, RecorderService.state.value.status, introduced, microphone)) {
            RecordTile.Tap.STOP -> {
                RecorderService.send(this, RecorderService.ACTION_STOP)
                say("녹음을 끝내고 저장합니다")
            }
            RecordTile.Tap.START -> start()
            RecordTile.Tap.OPEN_APP -> {
                say("앱에서 녹음을 시작해 주세요")
                startActivity(
                    Intent(this, MainActivity::class.java).putExtra(RecorderService.EXTRA_OPEN_RECORDER, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
            RecordTile.Tap.NOTHING -> Unit
        }
    }

    /** Stays until the service is in the foreground, or says why it is not. */
    private suspend fun start() {
        RecorderService.clearMessage()
        if (runCatching { RecorderService.start(this) }.isFailure) return say("녹음을 시작할 수 없어요")
        val ui = withTimeoutOrNull(START_WAIT_MS) {
            RecorderService.state.first { it.status != RecorderService.Status.IDLE || it.message != null }
        }
        val problem = ui?.message
        if (problem != null) {
            say(problem)
            RecorderService.clearMessage()
        } else if (ui != null) {
            say("녹음을 시작했어요")
        }
    }

    private fun say(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()

    private companion object {
        const val START_WAIT_MS = 5_000L
    }
}

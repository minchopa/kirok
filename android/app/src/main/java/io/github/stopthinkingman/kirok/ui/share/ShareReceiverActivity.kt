package io.github.stopthinkingman.kirok.ui.share

import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.util.NetworkGate
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.stopthinkingman.kirok.MainActivity
import io.github.stopthinkingman.kirok.data.imports.ImportBatch
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.prefs.ThemeMode
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.theme.KirokTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Exported entry point for "공유 → Kirok으로 정리" (§6.11, §9.2). Isolated from MainActivity on purpose:
 * it only reads EXTRA_STREAM URIs, copies them into private storage right away (the grant is temporary), and shows the
 * I6 confirmation. Other extras and nested intents are never read or forwarded.
 */
class ShareReceiverActivity : ComponentActivity() {
    private val vm: ShareViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val s = kotlinx.coroutines.runBlocking { graph.settings.current() }
        if (!s.onboardingDone || !s.consentGiven) {
            // Nothing is stored before consent: hand over to onboarding (no data forwarded) and stop.
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish(); return
        }
        // Idempotent: a config change keeps the ViewModel; after process death a new one stages again.
        vm.start(streams(intent))
        setContent {
            KirokTheme(s.themeMode) {
                val state by vm.state.collectAsState()
                when (val st = state) {
                    ShareState.Copying -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(12.dp))
                            Text("파일을 가져오는 중…", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    is ShareState.Ready -> ImportConfirmSheet(
                        st.batch,
                        onStart = { t -> vm.commit(queue = true, template = t) { done(it, true) } },
                        onListOnly = { vm.commit(queue = false, template = RecordingType.AUTO) { done(it, false) } },
                        onCancel = { vm.cancel(); finish() },
                        onOpen = { id -> openRecording(id) },
                    )
                    is ShareState.Empty -> {
                        Toast.makeText(this, st.message, Toast.LENGTH_LONG).show()
                        vm.cancel(); finish()
                    }
                }
            }
        }
    }

    private fun done(count: Int, queued: Boolean) {
        // v3.1 §1.6: Wi-Fi only on mobile data → the queue holds it; say so.
        val wifi = if (queued && vm.wifiWaiting) " · ${WifiWait.QUEUED_SNACK}" else ""
        Toast.makeText(this, if (queued) "${count}개 전사를 시작합니다$wifi" else "${count}개를 목록에 추가했습니다", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun openRecording(id: Long) {
        vm.cancel()
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(io.github.stopthinkingman.kirok.worker.Notifications.EXTRA_RECORDING_ID, id),
        )
        finish()
    }

    companion object {
        /** Only EXTRA_STREAM is read. */
        fun streams(intent: Intent?): List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(runCatching { intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull())
            Intent.ACTION_SEND_MULTIPLE ->
                runCatching { intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull().orEmpty().filterNotNull()
            else -> emptyList()
        }.distinct()
    }
}

sealed interface ShareState {
    data object Copying : ShareState
    data class Ready(val batch: ImportBatch) : ShareState
    data class Empty(val message: String) : ShareState
}

class ShareViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app.graph
    val state = MutableStateFlow<ShareState>(ShareState.Copying)
    private var started = false
    private var committed = false

    fun start(uris: List<Uri>) {
        if (started) return
        started = true
        viewModelScope.launch {
            if (uris.isEmpty()) { state.value = ShareState.Empty("받은 오디오 파일이 없어요"); return@launch }
            val batch = runCatching { g.imports.stageShared(uris) }.getOrElse { ImportBatch(emptyList(), emptyList()) }
            state.value = if (batch.items.isEmpty()) {
                ShareState.Empty(batch.rejected.firstOrNull()?.let { "${it.first}: ${it.second.ko}" } ?: "가져올 수 있는 파일이 없어요")
            } else ShareState.Ready(batch)
        }
    }

    /** Set before onDone: the queued files will wait for Wi-Fi. */
    var wifiWaiting = false
        private set

    fun commit(queue: Boolean, template: RecordingType, onDone: (Int) -> Unit) {
        val batch = (state.value as? ShareState.Ready)?.batch ?: return
        if (committed) return
        committed = true
        viewModelScope.launch {
            val chosen = batch.items.filter { it.existingId == null || (queue && it.existingDeleted) }
            chosen.forEach { runCatching { g.detector.importItem(it, queue, template, enqueue = false) } }
            if (queue && chosen.isNotEmpty()) WorkScheduler.enqueueTranscribe(getApplication())
            wifiWaiting = WifiWait.showsWaiting(g.settings.current().wifiOnly, NetworkGate.isMetered(getApplication()))
            // Copies kept for deleted duplicates that were not re-imported are removed now.
            runCatching { g.imports.discard(ImportBatch(batch.items.filter { it !in chosen && it.existingId != null }, emptyList())) }
            onDone(chosen.size)
        }
    }

    fun cancel() {
        if (committed) return
        committed = true
        (state.value as? ShareState.Ready)?.batch?.let { b -> viewModelScope.launch { g.imports.discard(b) } }
    }

    override fun onCleared() {
        // Activity dismissed without a choice (back, swipe from recents): leave nothing behind.
        if (!committed) (state.value as? ShareState.Ready)?.batch?.let { b ->
            kotlinx.coroutines.runBlocking { runCatching { g.imports.discard(b) } }
        }
    }
}

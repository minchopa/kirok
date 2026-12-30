package io.github.stopthinkingman.kirok.data.library

import android.content.Context
import android.os.Build
import androidx.room.InvalidationTracker
import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.LibraryClient
import io.github.stopthinkingman.kirok.util.NetworkGate
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit

/** "PC 웹 뷰어": when a round of [LibrarySync] runs, and what the settings show of it. */
class LibraryRunner(private val context: Context, private val graph: AppGraph, private val scope: CoroutineScope) {
    enum class Outcome { OFF, DONE, LEFT, HELD, FAILED }
    data class Status(val running: Boolean = false, val error: String? = null)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status
    private val lock = Mutex()
    private val sql by lazy { RoomBackupSql(graph.db) }
    private val cache get() = File(context.filesDir, "library/web.json")
    /** The app is on the screen: changes go out at once, and the web is asked every minute. */
    @Volatile private var visible = false
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)

    /** At the start of the app. */
    @OptIn(FlowPreview::class)
    fun watch() {
        graph.db.invalidationTracker.addObserver(object : InvalidationTracker.Observer("recordings", "summaries", "speaker_aliases", "transcript_edits", "collections") {
            override fun onInvalidated(tables: Set<String>) { changes.tryEmit(Unit) }
        })
        scope.launch {
            changes.debounce(SETTLE_MS).collect {
                runCatching {
                    if (!graph.settings.current().webLibraryActive) return@runCatching
                    if (visible) sync() else WorkScheduler.enqueueLibrarySync(context, delayMs = WorkScheduler.LIBRARY_DELAY_MS)
                }
            }
        }
    }

    fun changed() { changes.tryEmit(Unit) }

    /** As long as the app is on the screen. */
    suspend fun whileVisible() {
        visible = true
        try {
            while (true) {
                // Not cut off in the middle when the screen goes away.
                scope.async { sync() }.await()
                delay(EVERY_MS)
            }
        } finally {
            visible = false
        }
    }

    private suspend fun client() = LibraryClient(graph.backup.client(graph.settings.current()), graph.readable.deviceId())

    suspend fun sync(deadlineMs: Long = Long.MAX_VALUE): Outcome = lock.withLock {
        withContext(Dispatchers.IO) { round(deadlineMs) }
    }

    private suspend fun round(deadlineMs: Long): Outcome {
        val s = graph.settings.current()
        if (!s.webLibraryActive || s.restoreInProgress) return Outcome.OFF
        if (!graph.bridgeSendAllowed()) return Outcome.HELD
        _status.value = Status(running = true)
        var error: String? = null
        val edits = WebEdits(sql, purge = { graph.deletes.purgeNow(listOf(it)) })
        try {
            val device = graph.readable.deviceId()
            val client = client()
            val r = LibrarySync(sql, client, edits, { graph.readable.scan(settings(), device) }, cache, ::allowed)
                .round { System.currentTimeMillis() < deadlineMs && graph.settings.current().let { it.webLibraryActive && !it.restoreInProgress } }
            if (r.held) return Outcome.HELD
            if (r.left) return Outcome.LEFT
            client.info(Build.MODEL.orEmpty().take(64), Instant.now().truncatedTo(ChronoUnit.SECONDS).toString())
            graph.settings.markWebLibrarySync(System.currentTimeMillis())
            return Outcome.DONE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is WifiOnlyHoldException || e is BridgeException.WifiOnlyHold) return Outcome.HELD
            error = message(e)
            return Outcome.FAILED
        } finally {
            _status.value = Status(error = error)
            if (edits.restored.isNotEmpty()) scope.launch { runCatching { graph.deletes.restoredOnWeb(edits.restored) } }
            if (edits.hidden.isNotEmpty()) scope.launch { runCatching { graph.deletes.deletedOnWeb(edits.hidden) } }
            // What the web changed is part of the next backup.
            if (edits.changed > 0) scope.launch { runCatching { WorkScheduler.backupIfActive(context, graph.settings.current()) } }
        }
    }

    /** Read by the scan in the middle of a round: what is excluded by then is not sent. */
    private fun settings() = kotlinx.coroutines.runBlocking { graph.settings.current() }

    private suspend fun allowed(bytes: Long): Boolean {
        val s = graph.settings.current()
        return UploadPolicy.decide(bytes, NetworkGate.route(context), s.cellularLimitBytes, s.wifiOnly) is UploadDecision.Allowed
    }

    suspend fun loginCode(): LibraryClient.LoginCode = client().loginCode()

    /** [deleteCopy]: throws, and stays on, when the PC cannot be asked to delete it. */
    suspend fun turnOff(deleteCopy: Boolean) {
        // Off first, so that a round that is on its way stops and none begins.
        graph.settings.setWebLibrary(false)
        WorkScheduler.cancelLibrarySync(context)
        lock.withLock {
            if (deleteCopy) try {
                client().deleteLibrary()
            } catch (e: Exception) {
                graph.settings.setWebLibrary(true)
                throw e
            }
            cache.delete()
        }
        _status.value = Status()
    }

    companion object {
        private const val SETTLE_MS = 5_000L
        private const val EVERY_MS = 60_000L

        fun message(e: Throwable): String = when {
            e is BridgeException.Unsupported -> "PC 브리지를 0.9.0 이상으로 업데이트해 주세요"
            e is BridgeException.Api && e.code == "library_disabled" -> "PC 브리지에서 웹 뷰어가 꺼져 있습니다"
            e is BridgeException.Api -> "동기화하지 못했습니다 (${e.code})"
            e is BridgeException -> BackupClient.messageKo(e)
            else -> "동기화하지 못했습니다"
        }
    }
}

package io.github.stopthinkingman.kirok.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.KirokApp
import io.github.stopthinkingman.kirok.data.backup.RestoredAudio
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingStateMachine
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.stt.MAI_TOO_LONG
import io.github.stopthinkingman.kirok.network.stt.MaiSplit
import io.github.stopthinkingman.kirok.network.stt.SendProgress
import io.github.stopthinkingman.kirok.network.stt.SendStore
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import kotlinx.coroutines.launch

/** "다시 시도" and "다시 보내기": the user asks for one more try, and what was sent before is counted anew. */
internal object UserRetry {
    /**
     * Asked and moved in one transaction, so a second press finds nothing to do: a recording that is on its way again keeps its
     * count. [explicit]: from the recording's own screen, where the user has it in front of them. From a notification the row
     * stays as automatic as it was, and the worker asks for its folder like for the budget, the Wi-Fi and the consent.
     */
    suspend fun start(g: AppGraph, id: Long, explicit: Boolean): RecordingEntity? = g.db.withTransaction {
        val row = g.recordings.get(id) ?: return@withTransaction null
        if (!may(row)) return@withTransaction null
        g.sends.told(id)
        g.retries.clear(id)
        g.recordings.transition(id, RecordingStateMachine.retryTarget(hasTranscript = false, hasInteraction = row.interactionId != null), "다시 시도 대기 중") {
            it.copy(attempts = 0, autoEligible = it.autoEligible && !explicit)
        }
    }

    fun may(row: RecordingEntity): Boolean = row.deletedAtMs == null && row.transcriptText == null &&
        (row.state == RecordingState.NEEDS_ACTION || row.state == RecordingState.RETRYING)

    /** [cost]: what it may add, in words; null when it costs nothing. */
    data class Offer(val id: Long, val cost: String?)

    /** The button for a recording that has stopped. None where the same would only happen again, or more than a press is needed. */
    fun offer(g: AppGraph, row: RecordingEntity, s: AppSettings): Offer? {
        val reason = row.stateReason.orEmpty()
        if (!helps(row, reason)) return null
        val engine = s.resolveEngine(row.durationMs) ?: return null
        val micros = extraMicros(row.durationMs, BudgetGuard(s.effectiveMicrosPerMinute(engine))::estimateMicros, engine) { g.sends.progress(row.id, it) }
        return Offer(row.id, costText(micros))
    }

    fun helps(row: RecordingEntity, reason: String): Boolean = may(row) && !RestoredAudio.isPlaceholder(row) &&
        reason !in setOf(MAI_TOO_LONG, MaiSplit.UNREADABLE, TranscribeWorker.AUDIO_GONE) && "처음부터 다시" !in reason

    /** What is left to send, at the rate of [engine]. Nothing when a server has it already or every answer is here. */
    fun extraMicros(durationMs: Long, estimate: (Long) -> Long, engine: SttEngineId, progress: (SttEngineId) -> SendProgress?): Long {
        if (engine == SttEngineId.ON_DEVICE) return 0
        if (SendStore.ENGINES.any { e -> progress(e)?.let { it.accepted || it.next == null && it.heard } == true }) return 0
        val p = progress(engine) ?: return estimate(durationMs)
        return p.pieces.indices.sumOf { if (p.pieces[it].state == SendProgress.State.DONE) 0L else estimate(p.ms(it)) }
    }

    fun costText(micros: Long): String? = when {
        micros <= 0 -> null
        micros < 10_000 -> "다시 보내면 $0.01 미만이 더 들 수 있습니다."
        else -> "다시 보내면 약 ${Money.format(micros)}가 더 들 수 있습니다."
    }
}

/** The button of the notification. Not exported: only the app's own notification reaches it. */
class ResendReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(Notifications.EXTRA_RECORDING_ID, -1)
        if (intent.action != ACTION || id < 0) return
        val app = context.applicationContext
        val pending = goAsync()
        (app as KirokApp).appScope.launch {
            try {
                Notifications.cancelAction(app, id)
                if (UserRetry.start(app.graph, id, explicit = false) != null) WorkScheduler.enqueueTranscribe(app)
            } finally {
                pending.finish()
            }
        }
    }

    companion object { const val ACTION = "io.github.stopthinkingman.kirok.RESEND" }
}

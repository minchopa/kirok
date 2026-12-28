package io.github.stopthinkingman.kirok.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.graph

/** Layer 1: woken by WorkManager when MediaStore audio changes, even if the app process was dead. */
class MediaTriggerWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        SignalPass.run(object : SignalPass.Steps {
            override suspend fun scan() { applicationContext.graph.detector.scan(ScanVia.SIGNAL) }
            // Appended, so this run isn't cancelled: the trigger listens from the end of this run on.
            override fun listen() = WorkScheduler.registerMediaTrigger(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
            override fun lookAgain() = WorkScheduler.recheckAfterSignal(applicationContext)
        })
        return Result.success()
    }
}

/**
 * One run of the trigger. It fires once and hears nothing until it is registered again, which is only after this run. A file
 * that appears after the scan has read the list and before that would wait for the 15-minute scan, so there is one more
 * look once the trigger listens again.
 */
object SignalPass {
    interface Steps {
        suspend fun scan()
        fun listen()
        fun lookAgain()
    }

    suspend fun run(s: Steps) {
        try {
            s.scan()
        } catch (_: Exception) {
            // The next look and the periodic scan are the safety net.
        } finally {
            s.listen()
            s.lookAgain()
        }
    }
}

/**
 * One more look: right after the trigger was registered again or the process started ([WorkScheduler.recheckAfterSignal]),
 * or a minute after a scan left unfinished files out.
 */
class RecheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val afterSignal = inputData.getBoolean(KEY_AFTER_SIGNAL, false)
        if (afterSignal) WorkScheduler.awaitMediaTrigger(applicationContext)
        runCatching { applicationContext.graph.detector.scan(ScanVia.RECHECK, auxiliarySaf = !afterSignal) }
        return Result.success()
    }

    companion object {
        const val KEY_AFTER_SIGNAL = "after_signal"
    }
}

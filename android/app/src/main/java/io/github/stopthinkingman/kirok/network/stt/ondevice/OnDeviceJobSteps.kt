package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Result of the diarization step; [Skipped] carries the note shown with the transcript. */
internal sealed interface DiarOutcome {
    class Assigned(val words: List<TranscriptWord>) : DiarOutcome
    class Skipped(val skip: DiarizationRules.Skip, val note: String) : DiarOutcome
}

/** [next] is opened after this. When that fails nobody else closes this, which holds the memory of a whole model. */
internal inline fun <T> AutoCloseable.closedOnFailure(next: () -> T): T = try {
    next()
} catch (e: Throwable) {
    runCatching { close() }
    throw e
}

/** The end of an on-device job, apart from the Android/native parts so it can be tested on the JVM. */
internal object OnDeviceJobSteps {
    /** A job goes on with the model it began with: whether another one was chosen, and is not here yet, does not matter to it. */
    fun canGoOn(store: SttCheckpointStore, jobRef: String, isReady: (String) -> Boolean): Boolean =
        store.load(jobRef.removePrefix("dev:"))?.modelId?.let(isReady) == true

    /**
     * Runs the native (uninterruptible) diarization and applies its result to [cp]. A worker stopped meanwhile is
     * noticed right after the native call, before anything is applied: the checkpoint on disk stays "pass complete",
     * so the next run starts at diarization instead of recognizing the recording again.
     */
    suspend fun diarize(cp: SttCheckpoint, store: SttCheckpointStore, run: () -> DiarOutcome) {
        val outcome = run()
        currentCoroutineContext().ensureActive()
        when (outcome) {
            is DiarOutcome.Assigned -> { cp.replaceWords(outcome.words); cp.diarized = true }
            is DiarOutcome.Skipped -> cp.diarizeNote = outcome.note
        }
        if (cp.diarizeNote != null) store.saveState(cp)
    }

    /**
     * Saves the transcript, then drops the job's files. [save] returns false when the row did not take the result;
     * then, and when [save] throws or is cancelled, the checkpoint stays for the next run. [ref] is the job
     * reference read before [save] clears it; other engines' references are left alone.
     */
    suspend fun saveThenDrop(ref: String?, save: suspend () -> Boolean, drop: suspend (String) -> Unit): Boolean {
        val saved = save()
        if (saved && ref?.startsWith("dev:") == true) withContext(NonCancellable) { runCatching { drop(ref) } }
        return saved
    }
}

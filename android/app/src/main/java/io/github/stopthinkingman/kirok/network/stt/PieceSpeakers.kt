package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
import io.github.stopthinkingman.kirok.report.ReportPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** One piece of a recording as it came back. The times of [words] count from [startMs]; their speakers mean something in this piece only. */
class SpeakerPiece(val startMs: Long, val endMs: Long, val words: List<TranscriptWord>)

/**
 * Finds out which speakers of the pieces are the same people. Called once all pieces are stored, with nothing left to send.
 *
 * Returns for every piece one entry for every word: a speaker that is the same person throughout the recording, or null for
 * a word that is left without one. Null instead of the whole: not possible here, and the transcript is kept without speakers.
 */
fun interface PieceSpeakers {
    suspend fun match(recordingId: Long, pieces: List<SpeakerPiece>): List<List<String?>>?

    companion object {
        val NONE = PieceSpeakers { _, _ -> null }
        /** Two minutes for the 46 that were measured, and as much longer as the recording is; never less, and no more than for two hours. */
        fun limitMs(recordingMs: Long): Long = recordingMs.coerceIn(MEASURED_MS, MAI_MAX_MS) * (2 * 60_000L) / MEASURED_MS
        private const val MEASURED_MS = 46 * 60_000L

        /** Begun this often without coming to an end (the process died), it is left out. */
        const val TRIES = 2

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /**
         * [matcher] within [limitMs]. Too late, failed or an answer that does not fit the words: null. It runs apart, because
         * native code does not stop when it is told to, and nothing may wait for it.
         */
        suspend fun within(matcher: PieceSpeakers, recordingId: Long, pieces: List<SpeakerPiece>, limitMs: Long): List<List<String?>>? {
            val work = scope.async {
                try { matcher.match(recordingId, pieces) } catch (e: Exception) { unexpected(e, isActive) } catch (_: OutOfMemoryError) { null } catch (e: LinkageError) { unexpected(e, isActive) }
            }
            val found = try { withTimeoutOrNull(limitMs) { work.await() } } finally { work.cancel() }
            return found?.takeIf { f -> f.size == pieces.size && f.indices.all { f[it].size == pieces[it].words.size } }
        }

        /** Not what came of being told to stop, nor of too little memory. */
        private fun unexpected(e: Throwable, waitedFor: Boolean): Nothing? {
            if (waitedFor && ReportPolicy.causes(e).none { it is OutOfMemoryError }) ErrorReporter.report(ReportDomain.DIARIZE, ReportCode.FAILED, throwable = e)
            return null
        }
    }
}

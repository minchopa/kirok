package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain

/** Why a voice step failed. The code is all that is ever logged: no name, vector, score or title. */
enum class VoiceFail(val reportCode: ReportCode) {
    TIMEOUT(ReportCode.TIMEOUT), AUDIO_OPEN(ReportCode.AUDIO_OPEN), DECODE(ReportCode.DECODE), EMBED(ReportCode.EMBED),
    TOO_SHORT(ReportCode.TOO_SHORT), INCONSISTENT(ReportCode.INCONSISTENT), DB(ReportCode.STORE),
}

object VoiceDiag {
    internal var sink: (String) -> Unit = { android.util.Log.i("KirokVoice", it) }

    fun note(code: VoiceFail, error: Throwable? = null) {
        runCatching { sink(code.name) }
        ErrorReporter.report(ReportDomain.VOICE, code.reportCode, throwable = error)
    }
}

/** The audio could not be opened (as opposed to decoded). */
class VoiceAudioOpenException(cause: Throwable) : Exception(cause)

/** Null on a failure, which leaves its [code]; cancellation passes through. */
internal suspend inline fun <T> attemptVoice(code: VoiceFail, block: suspend () -> T): T? = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Throwable) {
    VoiceDiag.note(if (e is VoiceAudioOpenException) VoiceFail.AUDIO_OPEN else code, e)
    null
}

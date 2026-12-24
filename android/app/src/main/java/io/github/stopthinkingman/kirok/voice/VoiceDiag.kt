package io.github.stopthinkingman.kirok.voice

/** Why a voice step failed. The code is all that is ever logged: no name, vector, score or title. */
enum class VoiceFail { TIMEOUT, AUDIO_OPEN, DECODE, EMBED, TOO_SHORT, INCONSISTENT, DB }

object VoiceDiag {
    internal var sink: (String) -> Unit = { android.util.Log.i("KirokVoice", it) }

    fun note(code: VoiceFail) { runCatching { sink(code.name) } }
}

/** The audio could not be opened (as opposed to decoded). */
class VoiceAudioOpenException(cause: Throwable) : Exception(cause)

/** Null on a failure, which leaves its [code]; cancellation passes through. */
internal suspend inline fun <T> attemptVoice(code: VoiceFail, block: suspend () -> T): T? = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Throwable) {
    VoiceDiag.note(if (e is VoiceAudioOpenException) VoiceFail.AUDIO_OPEN else code)
    null
}

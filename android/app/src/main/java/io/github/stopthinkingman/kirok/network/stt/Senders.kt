package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.report.ReportCode
import java.util.UUID

/** What [SendRun] needs of an engine (see [SendRun.Env]), and its failures in the words [AutoSend] goes by. */
internal interface Sender {
    suspend fun send(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, job: String?): Transcript
    suspend fun result(job: String, listener: TranscribeListener): Transcript = error("no jobs")
    suspend fun recover(job: String): Transcript? = null
}

internal class MaiSender(private val client: TranscribeEngine) : Sender {
    override suspend fun send(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, job: String?) =
        client.transcribe(audio, options, listener)
}

/** The PC answers in the request itself. One that is repeated keeps its name, so that the PC can tell. */
internal class PcSender(private val client: BridgeLocalSttClient) : Sender {
    override suspend fun send(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, job: String?) =
        client.submit(job?.removePrefix("br:") ?: UUID.randomUUID().toString(), audio, options, listener)
    override suspend fun recover(job: String) = client.ask(job)
}

/**
 * Gemini takes a recording on and works on it by itself, so there are two halves: until it has it, and asking for the result.
 *
 * [kept]: the file that a run held by "Wi‑Fi에서만" left there; the first request continues with it. [clean]: deletes any other
 * file the recording still has there; false when that is not certain, and then nothing is uploaded over its name.
 */
internal class GeminiSender(
    private val client: GeminiTranscribeClient, private var kept: String? = null,
    private val clean: suspend () -> Boolean = { true }, private val fileName: suspend () -> String? = { null },
) : Sender {
    override suspend fun send(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, job: String?): Transcript {
        val uploaded = kept
        kept = null
        if (uploaded == null && !clean()) throw EngineException(NOT_CLEANED, retryable = true, reportCode = ReportCode.OFFLINE)
        var left = false
        val taken = try {
            client.submit(audio.anonymous(), options, listener, uploaded) {
                left = true
                listener.onInteractionCreated("gemini")
            }
        } catch (e: GeminiException) {
            throw if (left) refusedOrLost(e) else free(e)
        }
        listener.onAccepted(taken.interactionId)
        return fetch(taken.interactionId, taken.fileName, listener)
    }

    override suspend fun result(job: String, listener: TranscribeListener) = fetch(job, fileName(), listener)

    private suspend fun fetch(job: String, file: String?, listener: TranscribeListener): Transcript = try {
        client.resume(job, file, listener)
    } catch (e: GeminiException) {
        // The job is over, or what it gave cannot be read. Everything else can be asked again.
        if (e.interactionGone) throw failure(e, e.messageKo, billing = Billing.UNKNOWN, code = 200)
        if (e is GeminiException.Protocol) throw failure(e, SendWords.GEMINI.unreadable, billing = Billing.UNKNOWN, code = 200)
        throw free(e)
    }

    private fun refusedOrLost(e: GeminiException): EngineException = when (e) {
        is GeminiException.Http -> if (MaiErrors.billing(e.code) == Billing.NOT_BILLED) free(e)
            else failure(e, SendWords.GEMINI.unanswered(e.code), billing = Billing.UNKNOWN, code = e.code)
        is GeminiException.Network -> if (e.sent) failure(e, SendWords.GEMINI.lost, billing = Billing.UNKNOWN, lost = true) else free(e)
        is GeminiException.Protocol -> failure(e, SendWords.GEMINI.unreadable, billing = Billing.UNKNOWN, code = 200)
        else -> free(e)
    }

    /** Nothing was paid for by this. */
    private fun free(e: GeminiException) = failure(e, e.messageKo, retryable = e.retryable, code = (e as? GeminiException.Http)?.code ?: (e as? GeminiException.Auth)?.code)

    private fun failure(e: GeminiException, text: String, retryable: Boolean = false, billing: Billing = Billing.NOT_BILLED, code: Int? = null, lost: Boolean = false) =
        EngineException(text, retryable, billing, code, cause = e, reportCode = if (lost) ReportCode.LOST_RESPONSE else ReportCodes.transcribe(e).code)

    private companion object { const val NOT_CLEANED = "Gemini에 남은 이전 파일을 지우지 못했습니다." }
}

package io.github.stopthinkingman.kirok.data.correct

import io.github.stopthinkingman.kirok.data.guess.GuessRules
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.CorrectRequest
import io.github.stopthinkingman.kirok.network.bridge.CorrectionWire
import io.github.stopthinkingman.kirok.network.bridge.GlossaryWire
import kotlinx.serialization.json.JsonElement

/**
 * "AI 보정(추측) 받기" (M3): sends the batches of one recording one by one to the PC bridge and stores the validated
 * candidates as PENDING guesses (source `ai`). Nothing reaches the transcript until the user accepts a guess.
 *
 * Started only by the button (never after transcription, on screen entry or in the background). There is no
 * "finished batches" record: pressing again sends from the start, and the bridge answers unchanged batches from its
 * in-memory job cache (same idempotency key) as long as it was not restarted.
 */
class CorrectRunner(
    private val call: suspend (CorrectRequest) -> JsonElement,
    /** `GuessStore.putAi`: one transaction per batch; returns how many guesses were stored. */
    private val store: suspend (recordingId: Long, sentHashes: Map<Int, String>, items: Map<Int, List<CorrectionWire>>) -> Int,
    /** Glossary terms worth sending with this batch text (`GlossaryRules.forBridge`). */
    private val glossary: suspend (String) -> List<GlossaryWire>,
    /** v3.1 W2 Wi-Fi gate, checked before every batch (same as the polish). */
    private val mayBridge: suspend () -> Boolean = { true },
) {
    class PausedForWifi(val progress: CorrectRules.Progress) : Exception("paused for Wi-Fi")

    suspend fun run(
        recordingId: Long, audioSha: String, list: List<EffectiveUtterance>, providers: List<String>,
        progress: (CorrectRules.Progress) -> Unit = {},
    ): CorrectRules.Progress {
        val batches = CorrectRules.batches(list)
        val skipped = CorrectRules.skippedLong(list)
        val textByWs = list.associate { it.wordStart to it.text }
        var received = 0
        var failed = 0
        progress(CorrectRules.Progress(0, batches.size, 0, 0, skipped))
        for ((i, batch) in batches.withIndex()) {
            if (!mayBridge()) throw PausedForWifi(CorrectRules.Progress(i, batches.size, received, failed, skipped))
            val gl = glossary(batch.joinToString("\n") { it.text }).takeIf { it.isNotEmpty() }
            val req = CorrectRequest(
                idempotencyKey = CorrectRules.idempotencyKey(audioSha, batch, gl),
                utterances = CorrectRules.wire(batch),
                glossary = gl,
                fallbackOrder = providers,
            )
            val items = try {
                CorrectRules.validate(batch, call(req))
            } catch (e: BridgeException.Api) {
                // Every provider gave an output that failed the bridge's own check: skip this batch, go on.
                if (e.code == "invalid_output") null else throw e
            }
            if (items == null) {
                failed++
            } else {
                val wsByU = batch.associate { it.u to it.wordStart }
                val byWs = items.groupBy { wsByU.getValue(it.u) }
                // The hash of the text as it was when sent: a result for an utterance edited meanwhile is dropped.
                val hashes = batch.associate { it.wordStart to GuessRules.hash(textByWs.getValue(it.wordStart)) }
                received += store(recordingId, hashes, byWs)
            }
            progress(CorrectRules.Progress(i + 1, batches.size, received, failed, skipped))
        }
        return CorrectRules.Progress(batches.size, batches.size, received, failed, skipped)
    }
}

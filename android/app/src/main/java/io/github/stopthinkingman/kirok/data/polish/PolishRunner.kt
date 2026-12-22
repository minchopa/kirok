package io.github.stopthinkingman.kirok.data.polish

import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.PolishedUtteranceEntity
import io.github.stopthinkingman.kirok.data.glossary.GlossaryRules
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.PolishRequest
import io.github.stopthinkingman.kirok.network.bridge.PolishUtteranceWire

data class PolishProgress(val doneBatches: Int, val totalBatches: Int, val rejected: Int, val skippedLong: Int = 0)

/**
 * Runs the batches of one recording sequentially (one request in flight, so a long polish never holds more than one
 * slot of the bridge's serial queue). Every batch is saved on its own: a PC going away mid-way resumes from the next one.
 */
class PolishRunner(
    private val db: AppDatabase,
    private val call: suspend (PolishRequest) -> List<PolishUtteranceWire>,
    private val clock: () -> Long = System::currentTimeMillis,
    /** v3.1 W2: checked before every batch; false stops with [PausedForWifi] (finished batches stay saved). */
    private val mayBridge: suspend () -> Boolean = { true },
) {
    /** Wi-Fi only is on and the device is on mobile data: resume later with "이어서 정리하기". */
    class PausedForWifi(val progress: PolishProgress) : Exception("paused for Wi-Fi")

    suspend fun run(
        recordingId: Long, audioSha: String, list: List<EffectiveUtterance>, providers: List<String>,
        progress: (PolishProgress) -> Unit = {},
    ): PolishProgress {
        val dao = db.polished()
        val done = dao.list(recordingId)
        val batches = PolishRules.batches(list, done)
        val skipped = PolishRules.skippedLong(list, done)
        val terms = db.glossary().all()
        var rejected = 0
        progress(PolishProgress(0, batches.size, 0, skipped))
        for ((i, batch) in batches.withIndex()) {
            if (!mayBridge()) throw PausedForWifi(PolishProgress(i, batches.size, rejected, skipped))
            val req = PolishRequest(
                idempotencyKey = PolishRules.idempotencyKey(audioSha, batch),
                utterances = PolishRules.wire(batch),
                glossary = GlossaryRules.forBridge(terms, batch.joinToString("\n") { it.text }).takeIf { it.isNotEmpty() },
                fallbackOrder = providers,
            )
            val result = PolishRules.validate(batch, call(req))
            if (result == null) rejected++ else save(recordingId, PolishRules.rows(recordingId, batch, result, clock()))
            progress(PolishProgress(i + 1, batches.size, rejected, skipped))
        }
        return PolishProgress(batches.size, batches.size, rejected, skipped)
    }

    /** Dropped silently when the recording was deleted meanwhile (its rows would only be purged again). */
    private suspend fun save(recordingId: Long, rows: List<PolishedUtteranceEntity>) {
        val rec = db.recordings().get(recordingId) ?: return
        if (rec.deletedAtMs != null) return
        db.polished().upsertAll(rows)
    }
}

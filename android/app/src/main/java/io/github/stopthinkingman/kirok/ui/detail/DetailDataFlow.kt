package io.github.stopthinkingman.kirok.ui.detail

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/** [effective] = [transcript] with the current edits: built once here and shared by everything on the detail screen. */
data class DetailData(
    val rec: RecordingEntity,
    val transcript: Transcript?,
    val summary: SummaryResult?,
    val effective: List<EffectiveUtterance>,
)

/**
 * The detail screen's data, off the main thread. The recording row changes often (state, note, star, tags) while its
 * transcript rarely does, so the JSON is parsed again only when its text changed, and the effective transcript rebuilt
 * only when the transcript or the edits changed. Everything goes out in one value: a new transcript is never shown with
 * the utterances of the old one.
 */
internal class DetailDataFlow(
    private val context: CoroutineContext = Dispatchers.Default,
    private val parseTranscript: (String) -> Transcript = { JSON.decodeFromString(Transcript.serializer(), it) },
    private val parseSummary: (String) -> SummaryResult = { JSON.decodeFromString(SummaryResult.serializer(), it) },
    private val build: (Transcript, List<TranscriptEditEntity>) -> List<EffectiveUtterance> = EffectiveTranscript::build,
) {
    /** The last result for one input (compared with equals). */
    private class Last<K, V>(private val make: (K) -> V) {
        private var key: K? = null
        private var value: V? = null
        private var filled = false
        @Suppress("UNCHECKED_CAST")
        fun get(k: K): V {
            if (!filled || key != k) { value = make(k); key = k; filled = true }
            return value as V
        }
    }

    fun of(rows: Flow<RecordingEntity?>, edits: Flow<List<TranscriptEditEntity>>): Flow<DetailData?> = flow {
        val transcript = Last<String, Transcript?> { js -> runCatching { parseTranscript(js) }.getOrNull() }
        val plain = Last<String, Transcript> { Transcript(it) }
        val summary = Last<String, SummaryResult?> { js -> runCatching { parseSummary(js) }.getOrNull() }
        val effective = Last<Pair<Transcript?, List<TranscriptEditEntity>>, List<EffectiveUtterance>> { (t, e) ->
            t?.let { build(it, e) }.orEmpty()
        }
        emitAll(combine(rows, edits) { rec, editRows ->
            rec?.let {
                // JSON first, then the plain text (rows without word data or with unreadable JSON).
                val t = it.transcriptJson?.let(transcript::get) ?: it.transcriptText?.let(plain::get)
                DetailData(it, t, it.summaryJson?.let(summary::get), effective.get(t to editRows))
            }
        })
    }.flowOn(context)

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}

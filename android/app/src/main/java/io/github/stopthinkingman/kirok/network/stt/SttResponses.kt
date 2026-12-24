package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.*
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import kotlin.math.roundToLong

internal fun AudioSource.body() = object : RequestBody() {
    override fun contentType() = mimeType.toMediaTypeOrNull()
    override fun contentLength() = if (sizeBytes > 0) sizeBytes else -1L
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { open().source().use { sink.writeAll(it) } }
}

internal fun JsonObject.str(key: String) = get(key)?.jsonPrimitive?.contentOrNull
private fun JsonObject.items(key: String) = (get(key) as? JsonArray).orEmpty().map { it.jsonObject }
/** Milliseconds, written as a whole or a decimal number. */
private fun JsonObject.ms(key: String): Long? = str(key)?.toDouble()?.also { require(it.isFinite()) { key } }?.roundToLong()
private fun JsonObject.speaker() = str("speaker")?.let { "speaker_$it" }

internal fun parseStt(root: JsonObject, engine: SttEngineId, azure: Boolean = false, modelWire: String = engine.wire, mayBeEmpty: Boolean = false): Transcript {
    val local = engine == SttEngineId.LOCAL_COHERE
    val data = if (local) root["transcript"] as? JsonObject ?: root else root
    val words = if (azure) data.items("phrases").flatMap { phrase ->
        phrase.items("words").ifEmpty { listOf(phrase) }.map {
            val start = it.ms("offsetMilliseconds") ?: 0L
            TranscriptWord(it.str("text").orEmpty(), start, start + (it.ms("durationMilliseconds") ?: 0), phrase.speaker())
        }
    } else data.items("words").ifEmpty { data.items("segments") }.map {
        fun time(key: String) = it.ms(key + "_ms") ?: ((it.str(key)?.toDouble() ?: 0.0) * 1000).roundToLong()
        TranscriptWord(it.str("word") ?: it.str("text").orEmpty(), time("start"), time("end"), if (local) null else it.speaker())
    }
    val text = if (azure) data.items("combinedPhrases").firstOrNull()?.str("text")
        ?: data.items("phrases").joinToString(" ") { it.str("text").orEmpty() }
    else data.str("text")
    // Empty is an answer only when the fields for one are there.
    require(!text.isNullOrBlank() || words.isNotEmpty() ||
        mayBeEmpty && if (azure) data["combinedPhrases"] is JsonArray || data["phrases"] is JsonArray else (data["text"] as? JsonPrimitive)?.isString == true)
    val cost = if (azure || local) null else (data["usage"] as? JsonObject)?.str("cost")?.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 1_000_000).roundToLong() }
    return Transcript(text ?: words.joinToString(" ") { it.text }, words, words.any { it.speaker != null }, modelWire, cost)
}

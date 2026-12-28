package io.github.stopthinkingman.kirok.network.gemini

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Flexible parser for completed `gemini-transcribe-1` interactions.
 *
 * Text: `output_text` → `outputs[].text` → `steps[].content[].text` → joined words.
 * Words: annotations under `outputs[]`, `steps[].content[]` or top level; each annotation may wrap a
 * `word_info` object or be flat. Keys: `text`/`word`, `start_offset`/`start_time`,
 * `end_offset`/`end_time`, `speaker`/`speaker_label`. Offsets may be "1.5s", seconds as a number,
 * or `{seconds, nanos}`. A word without `text` is cut out of the text it annotates with `start_index`/`end_index`.
 * The speaker is kept exactly as Gemini wrote it: names and voice links are stored under it.
 */
object TranscriptResponseParser {

    fun parse(root: JsonObject): Transcript {
        /** One place of the answer that may hold the transcript. */
        class Found { val words = mutableListOf<TranscriptWord>(); val texts = mutableListOf<String>() }

        fun Found.collect(items: JsonElement?) = (items as? JsonArray)?.forEach { i ->
            val item = i as? JsonObject ?: return@forEach
            val text = str(item["text"])?.also { texts += it }
            val source = text?.encodeToByteArray()
            for (key in listOf("annotations", "words")) (item[key] as? JsonArray)?.forEach { a -> (a as? JsonObject)?.let { parseWord(it, source) }?.let(words::add) }
        }
        fun inside(key: String, child: String) = Found().apply { (root[key] as? JsonArray)?.forEach { collect((it as? JsonObject)?.get(child)) } }

        val output = str(root["output_text"])
        val places = listOf(
            Found().apply { collect(root["outputs"]) }, inside("outputs", "content"), inside("steps", "content"), inside("steps", "outputs"),
            Found().apply { (root["annotations"] as? JsonArray)?.forEach { a -> (a as? JsonObject)?.let { parseWord(it, output?.encodeToByteArray()) }?.let(words::add) } },
        )
        // The same transcript may be given in more than one of these places: what another place has said already is left out.
        val words = mutableListOf<TranscriptWord>()
        val texts = mutableListOf<String>()
        for (p in places) {
            val known = words.toSet(); val said = texts.toSet()
            words += p.words.filter { it !in known }
            texts += p.texts.filter { it.isNotBlank() && it !in said }
        }
        val sorted = words.sortedWith(compareBy({ it.startMs }, { it.endMs }))
        val text = output?.takeIf { it.isNotBlank() }
            ?: texts.joinToString("\n").takeIf { it.isNotBlank() }
            ?: Transcript.joinWords(sorted.map { it.text })
        return Transcript(
            text = text.trim(),
            words = sorted,
            diarized = sorted.any { it.speaker != null },
        )
    }

    /** An answer without a word is one only when the fields for the text are there: a form this app does not know is not silence. */
    fun saysNothing(root: JsonObject): Boolean {
        if (str(root["output_text"]) != null) return true
        val outer = listOf("outputs", "steps").flatMap { (root[it] as? JsonArray).orEmpty() }.mapNotNull { it as? JsonObject }
        val items = outer + listOf("content", "outputs").flatMap { k -> outer.flatMap { (it[k] as? JsonArray).orEmpty() } }.mapNotNull { it as? JsonObject }
        return if (outer.isEmpty()) root["outputs"] is JsonArray || root["steps"] is JsonArray else items.any { str(it["text"]) != null }
    }

    /** [source]: UTF-8 bytes of the text the annotation belongs to. */
    internal fun parseWord(annotation: JsonObject, source: ByteArray? = null): TranscriptWord? {
        val o = (annotation["word_info"] as? JsonObject) ?: (annotation["wordInfo"] as? JsonObject) ?: annotation
        val text = str(o["text"]) ?: str(o["word"]) ?: source?.let { slice(it, annotation, o) } ?: return null
        val start = offsetMs(o["start_offset"] ?: o["start_time"] ?: o["startOffset"] ?: o["startTime"] ?: o["start"])
        val end = offsetMs(o["end_offset"] ?: o["end_time"] ?: o["endOffset"] ?: o["endTime"] ?: o["end"])
        if (start == null && end == null) return null
        val speaker = speaker(o["speaker"] ?: o["speaker_label"] ?: o["speakerLabel"] ?: o["speaker_tag"] ?: o["speakerTag"]
            ?: annotation["speaker"] ?: annotation["speaker_label"])
        val s = start ?: end!!
        return TranscriptWord(text = text, startMs = s, endMs = maxOf(end ?: s, s), speaker = speaker)
    }

    /**
     * `start_index`/`end_index` are byte offsets into the UTF-8 text. Both are clamped to the text and moved back to the
     * start of the character they fall into, so neighbouring words never share or split one. A zero start may be left out.
     */
    private fun slice(source: ByteArray, annotation: JsonObject, o: JsonObject): String? {
        fun index(snake: String, camel: String): Long? =
            listOf(o[snake], o[camel], annotation[snake], annotation[camel]).firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }
        fun boundary(index: Long): Int {
            var i = index.coerceIn(0L, source.size.toLong()).toInt()
            while (i in 1 until source.size && source[i].toInt() and 0xC0 == 0x80) i--
            return i
        }
        val end = boundary(index("end_index", "endIndex") ?: return null)
        val start = boundary(index("start_index", "startIndex") ?: 0L)
        if (start >= end) return null
        return source.decodeToString(start, end).trim().takeIf { it.isNotEmpty() }
    }

    internal fun offsetMs(e: JsonElement?): Long? = when (e) {
        null, JsonNull -> null
        is JsonPrimitive -> {
            if (e.isString) {
                val s = e.content.trim()
                when {
                    s.endsWith("ms") -> s.removeSuffix("ms").toDoubleOrNull()?.let { Math.round(it) }
                    s.endsWith("s") -> s.removeSuffix("s").toDoubleOrNull()?.let { Math.round(it * 1000) }
                    s.contains(':') -> hmsToMs(s)
                    else -> s.toDoubleOrNull()?.let { Math.round(it * 1000) }
                }
            } else {
                e.doubleOrNull?.let { Math.round(it * 1000) }
            }
        }
        is JsonObject -> {
            val sec = (e["seconds"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() } ?: 0L
            val nanos = (e["nanos"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() } ?: 0L
            sec * 1000 + nanos / 1_000_000
        }
        is JsonArray -> null
    }

    private fun hmsToMs(s: String): Long? {
        val parts = s.split(':')
        var total = 0.0
        for (p in parts) total = total * 60 + (p.toDoubleOrNull() ?: return null)
        return Math.round(total * 1000)
    }

    private fun speaker(e: JsonElement?): String? = when (e) {
        null, JsonNull -> null
        is JsonPrimitive -> e.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        else -> null
    }

    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
}

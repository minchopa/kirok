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
 * or `{seconds, nanos}`.
 */
object TranscriptResponseParser {

    fun parse(root: JsonObject): Transcript {
        val words = mutableListOf<TranscriptWord>()
        val texts = mutableListOf<String>()

        fun collectContent(item: JsonObject) {
            str(item["text"])?.let { texts += it }
            (item["annotations"] as? JsonArray)?.forEach { a -> (a as? JsonObject)?.let { parseWord(it) }?.let(words::add) }
            (item["words"] as? JsonArray)?.forEach { a -> (a as? JsonObject)?.let { parseWord(it) }?.let(words::add) }
        }

        (root["outputs"] as? JsonArray)?.forEach { o ->
            (o as? JsonObject)?.let { out ->
                collectContent(out)
                (out["content"] as? JsonArray)?.forEach { c -> (c as? JsonObject)?.let(::collectContent) }
            }
        }
        (root["steps"] as? JsonArray)?.forEach { s ->
            (s as? JsonObject)?.let { step ->
                (step["content"] as? JsonArray)?.forEach { c -> (c as? JsonObject)?.let(::collectContent) }
                (step["outputs"] as? JsonArray)?.forEach { c -> (c as? JsonObject)?.let(::collectContent) }
            }
        }
        (root["annotations"] as? JsonArray)?.forEach { a -> (a as? JsonObject)?.let { parseWord(it) }?.let(words::add) }

        val sorted = words.sortedWith(compareBy({ it.startMs }, { it.endMs }))
        val text = str(root["output_text"])?.takeIf { it.isNotBlank() }
            ?: texts.filter { it.isNotBlank() }.joinToString("\n").takeIf { it.isNotBlank() }
            ?: Transcript.joinWords(sorted.map { it.text })
        return Transcript(
            text = text.trim(),
            words = sorted,
            diarized = sorted.any { it.speaker != null },
        )
    }

    internal fun parseWord(annotation: JsonObject): TranscriptWord? {
        val o = (annotation["word_info"] as? JsonObject) ?: (annotation["wordInfo"] as? JsonObject) ?: annotation
        val text = str(o["text"]) ?: str(o["word"]) ?: return null
        val start = offsetMs(o["start_offset"] ?: o["start_time"] ?: o["startOffset"] ?: o["startTime"] ?: o["start"])
        val end = offsetMs(o["end_offset"] ?: o["end_time"] ?: o["endOffset"] ?: o["endTime"] ?: o["end"])
        if (start == null && end == null) return null
        val speaker = speaker(o["speaker"] ?: o["speaker_label"] ?: o["speakerLabel"] ?: o["speaker_tag"] ?: o["speakerTag"]
            ?: annotation["speaker"] ?: annotation["speaker_label"])
        val s = start ?: end!!
        return TranscriptWord(text = text, startMs = s, endMs = maxOf(end ?: s, s), speaker = speaker)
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

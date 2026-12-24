package io.github.stopthinkingman.kirok.data.diarize

import io.github.stopthinkingman.kirok.data.model.EvidenceRef
import io.github.stopthinkingman.kirok.data.model.Transcript
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Summary items point at utterances by number ("▶ 03:12", `EvidenceRef.u`). Adding speakers splits utterances and moves
 * the numbers. An old utterance still begins where a new one begins, so its number is found again by its first word.
 * Separating again may also join utterances: then the number is that of the one its first word is in now.
 */
object EvidenceShift {
    private val json = Json { ignoreUnknownKeys = true }

    /** Old number → new number, or null when nothing moves. An utterance of another transcript → null as well. */
    fun map(oldStarts: List<Int>, newStarts: List<Int>, joined: Boolean = false): Map<Int, Int>? {
        if (oldStarts == newStarts) return null
        if (joined) return oldStarts.withIndex().associate { (n, ws) -> n to newStarts.indexOfLast { it <= ws }.coerceAtLeast(0) }
        val at = newStarts.withIndex().associate { (n, ws) -> ws to n }
        if (oldStarts.any { it !in at }) return null
        return oldStarts.withIndex().associate { (n, ws) -> n to at.getValue(ws) }
    }

    /** For a summary that was being made while the speakers came. [sentStarts]: first word of each utterance that was sent, by number. */
    fun move(evidence: List<EvidenceRef>, sentStarts: List<Int>?, transcriptJson: String?): List<EvidenceRef> {
        if (sentStarts == null || evidence.isEmpty()) return evidence
        val now = transcriptJson?.let { runCatching { json.decodeFromString(Transcript.serializer(), it) }.getOrNull() } ?: return evidence
        val starts = now.utterances().map { it.wordStart }
        val shift = map(sentStarts, starts)
            ?: map(sentStarts, starts, joined = true).takeIf { now.diarizedBy == Transcript.BY_DEVICE && sentStarts.all { it in now.words.indices } }
            ?: return evidence
        return evidence.map { e -> e.copy(u = e.u.map { shift[it] ?: it }.distinct()) }
    }

    /** Rewrites a stored `SummaryResult`; every other field stays as it is. Null: nothing to change. */
    fun apply(resultJson: String?, shift: Map<Int, Int>): String? {
        val obj = resultJson?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() } as? JsonObject ?: return null
        val evidence = obj["evidence"] as? JsonArray ?: return null
        val moved = JsonArray(evidence.map { e ->
            val us = (e as? JsonObject)?.get("u") as? JsonArray ?: return@map e
            JsonObject(e + ("u" to JsonArray(us.map { u -> (u as? JsonPrimitive)?.intOrNull?.let { shift[it] }?.let(::JsonPrimitive) ?: u }.distinct())))
        })
        return if (moved == evidence) null else JsonObject(obj + ("evidence" to moved)).toString()
    }
}

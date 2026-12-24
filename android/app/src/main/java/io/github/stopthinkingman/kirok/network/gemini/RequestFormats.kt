package io.github.stopthinkingman.kirok.network.gemini

import java.util.concurrent.ConcurrentHashMap

/** How the transcription request is written, in the order they are tried. The names are all that is ever logged. */
enum class RequestFormat {
    /** As documented: options inside `mode`, with `custom_vocabulary`. */
    REQ_NESTED_VOCAB,

    /** The same without the vocabulary: words and speakers matter more than the glossary. */
    REQ_NESTED,

    /** What v0.10.1 sent, so that this order never fails where that version worked. */
    REQ_FLAT,
}

/**
 * Which formats to try. One that was refused (400) is skipped from then on, but only once a later one was accepted for
 * the same request: a wrong key or an expired file is a 400 too and says nothing about the format. A refused vocabulary
 * is skipped for the same words only, as a single one of them may be the reason, until [SEVERAL] different ones were
 * refused. Kept in memory, for the life of the process.
 */
class RequestFormats(private val log: (String) -> Unit = { android.util.Log.i("KirokGemini", it) }) {
    private val refused: MutableSet<Pair<String, RequestFormat>> = ConcurrentHashMap.newKeySet()

    private val refusedWords: MutableSet<Pair<String, List<String>>> = ConcurrentHashMap.newKeySet()

    fun order(model: String, vocabulary: List<String>): List<RequestFormat> = RequestFormat.entries.filter {
        when (it) {
            RequestFormat.REQ_FLAT -> true
            RequestFormat.REQ_NESTED -> model to it !in refused
            RequestFormat.REQ_NESTED_VOCAB -> vocabulary.isNotEmpty() && model to it !in refused && model to vocabulary !in refusedWords
        }
    }

    fun accepted(model: String, format: RequestFormat, refusedBefore: List<RequestFormat>, vocabulary: List<String>) {
        for (f in refusedBefore) when (f) {
            RequestFormat.REQ_NESTED_VOCAB -> {
                refusedWords += model to vocabulary
                // Nested without words is refused too, or many different words are: it is the format.
                if (RequestFormat.REQ_NESTED in refusedBefore || refusedWords.count { it.first == model } >= SEVERAL) refused += model to f
            }
            else -> refused += model to f
        }
        runCatching { log(format.name) }
    }

    private companion object { const val SEVERAL = 3 }
}

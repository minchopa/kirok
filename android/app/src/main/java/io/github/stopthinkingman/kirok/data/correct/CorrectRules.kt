package io.github.stopthinkingman.kirok.data.correct

import io.github.stopthinkingman.kirok.data.guess.GuessRules
import io.github.stopthinkingman.kirok.data.guess.TermSuggestRules
import io.github.stopthinkingman.kirok.data.polish.PolishRules
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.CorrectionWire
import io.github.stopthinkingman.kirok.network.bridge.GlossaryWire
import io.github.stopthinkingman.kirok.network.bridge.PolishUtteranceWire
import io.github.stopthinkingman.kirok.util.Hashing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One utterance sent for AI correction: [u] = stable utterance number, [text] = the trimmed text the bridge sees. */
data class CorrectItem(val u: Int, val wordStart: Int, val text: String)

/** One guess to store: occurrence [nth] of [from] in the utterance's current text. */
data class AiGuess(
    val wordStart: Int, val from: String, val to: String, val nth: Int,
    val kind: String, val confidence: String, val reason: String,
)

/**
 * Pure rules of "AI 보정(추측)" (M3). [validate] is the bridge's `correct.ValidateItems` again on the phone; both read
 * `bridge/internal/correct/testdata/validate_vectors.json` in their tests and must agree on every vector. Lengths are
 * code points, trimming is Go's `unicode.IsSpace`, so the two never disagree on a character.
 */
object CorrectRules {
    const val MIN_FROM = 2
    const val MAX_FROM = 30
    const val MAX_PER_UTTERANCE = 5
    const val MAX_PER_ITEM = 3
    const val MAX_REASON = 60
    const val BATCH_FLOOR = 40
    const val BATCH_PERCENT = 20
    val KINDS = listOf("name", "homophone", "cut", "other")
    val CONFIDENCES = setOf("high", "medium")
    const val PROMPT_VERSION = "correct-v1"

    private val json = Json

    // ---- character rules (code points, same as Go)

    fun isGoSpace(cp: Int): Boolean = when {
        cp in 0x09..0x0D || cp == 0x20 || cp == 0x85 || cp == 0xA0 -> true
        cp <= 0xFF -> false
        else -> Character.getType(cp).toByte().let {
            it == Character.SPACE_SEPARATOR || it == Character.LINE_SEPARATOR || it == Character.PARAGRAPH_SEPARATOR
        }
    }

    fun trim(s: String): String {
        var a = 0
        var b = s.length
        while (a < b) { val cp = s.codePointAt(a); if (!isGoSpace(cp)) break; a += Character.charCount(cp) }
        while (b > a) { val cp = s.codePointBefore(b); if (!isGoSpace(cp)) break; b -= Character.charCount(cp) }
        return s.substring(a, b)
    }

    fun len(s: String): Int = s.codePointCount(0, s.length)

    fun norm(s: String): String = buildString {
        s.codePoints().forEach { cp -> if (Character.isLetter(cp) || Character.isDigit(cp)) appendCodePoint(Character.toLowerCase(cp)) }
    }

    fun digits(s: String): String = buildString { s.codePoints().forEach { cp -> if (Character.isDigit(cp)) appendCodePoint(cp) } }

    fun occ(text: String, from: String): Int = GuessRules.occurrences(text, from).size

    private fun hasControl(s: String) = s.codePoints().anyMatch { Character.isISOControl(it) }

    fun cleanReason(s: String): String {
        val mapped = buildString { s.codePoints().forEach { cp -> if (Character.isISOControl(cp)) append(' ') else appendCodePoint(cp) } }
        val t = trim(mapped)
        return if (len(t) <= MAX_REASON) t else t.substring(0, t.offsetByCodePoints(0, MAX_REASON))
    }

    // ---- batches

    /** 40 utterances / 6000 chars like the polish; blank utterances and ones over the bridge limit ([tooLong]) are not sent. */
    fun batches(list: List<EffectiveUtterance>): List<List<CorrectItem>> {
        val out = mutableListOf<List<CorrectItem>>()
        var cur = mutableListOf<CorrectItem>()
        var chars = 0
        for (u in list) {
            val text = trim(u.text)
            val n = len(text)
            if (n == 0 || tooLong(u)) continue
            if (cur.isNotEmpty() && (cur.size >= PolishRules.BATCH_UTTERANCES || chars + n > PolishRules.BATCH_CHARS)) {
                out += cur; cur = mutableListOf(); chars = 0
            }
            cur += CorrectItem(u.n, u.wordStart, text)
            chars += n
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    private fun tooLong(u: EffectiveUtterance) = len(trim(u.text)) > PolishRules.BRIDGE_MAX_CHARS

    /** Utterances [batches] leaves out because the bridge refuses a text this long; the user is told how many. */
    fun skippedLong(list: List<EffectiveUtterance>): Int = list.count(::tooLong)

    fun wire(batch: List<CorrectItem>) = batch.map { PolishUtteranceWire(it.u, it.text) }

    /** Same text and glossary → same key, so pressing again is answered from the bridge's job cache. */
    fun idempotencyKey(audioSha: String, batch: List<CorrectItem>, glossary: List<GlossaryWire>?): String {
        val sb = StringBuilder()
        for (i in batch) sb.append(i.u).append('\t').append(i.text).append('\n')
        sb.append('\u0000')
        for (g in glossary.orEmpty()) sb.append(g.term).append('\u0001').append(g.misheard.orEmpty().joinToString("\u0002")).append('\n')
        return "$audioSha:$PROMPT_VERSION:" + Hashing.sha256Hex(sb.toString()).take(16)
    }

    // ---- validation (mirror of the bridge)

    /** [raw] model / bridge output as text (code fences allowed). Null = the whole batch failed. */
    fun validateRaw(sent: List<CorrectItem>, raw: String, nameOnly: Boolean = false): List<CorrectionWire>? {
        var t = trim(raw)
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```")
            t = trim(t).removeSuffix("```")
        }
        val el = runCatching { json.parseToJsonElement(t) }.getOrNull() ?: return null
        return validate(sent, el, nameOnly)
    }

    /** [result] the bridge's `result` object. Null = the whole batch failed (not an object, no array, too much change). */
    fun validate(sent: List<CorrectItem>, result: JsonElement, nameOnly: Boolean = false): List<CorrectionWire>? {
        val obj = result as? JsonObject ?: return null
        val arr = obj["corrections"] as? JsonArray ?: return null
        val texts = sent.associate { it.u to it.text }
        val kinds = if (nameOnly) setOf("name") else KINDS.toSet()
        val kept = mutableListOf<CorrectionWire>()
        for (el in arr) {
            val c = parseItem(el) ?: continue
            val text = texts[c.u] ?: continue
            if (!itemOk(c, text, kinds)) continue
            if (kept.any { it.u == c.u && it.from == c.from }) continue
            kept += c
        }
        val per = HashMap<Int, Int>()
        val capped = kept.filter { c -> (per[c.u] ?: 0).let { n -> if (n >= MAX_PER_UTTERANCE) false else { per[c.u] = n + 1; true } } }
        val total = sent.sumOf { len(it.text) }
        val changed = capped.sumOf { maxOf(len(it.from), len(it.to)).toLong() * occ(texts.getValue(it.u), it.from) }
        if (changed > BATCH_FLOOR && changed * 100 > total.toLong() * BATCH_PERCENT) return null
        return sent.flatMap { s -> capped.filter { it.u == s.u } }
    }

    private fun parseItem(el: JsonElement): CorrectionWire? {
        val o = el as? JsonObject ?: return null
        val up = o["u"] as? JsonPrimitive ?: return null
        if (up.isString || !Regex("-?[0-9]+").matches(up.content)) return null
        val u = up.content.toIntOrNull() ?: return null
        fun str(k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val from = str("from") ?: return null
        val to = str("to") ?: return null
        return CorrectionWire(u, trim(from), trim(to), str("kind").orEmpty(), str("confidence").orEmpty(), cleanReason(str("reason").orEmpty()))
    }

    private fun itemOk(c: CorrectionWire, text: String, kinds: Set<String>): Boolean {
        val nf = len(c.from)
        if (nf < MIN_FROM || nf > MAX_FROM) return false
        if (occ(text, c.from) == 0) return false
        val nt = len(c.to)
        if (nt == 0 || c.to == c.from || nt > 2 * nf + 10) return false
        if (norm(c.from) == norm(c.to) || digits(c.from) != digits(c.to)) return false
        if (hasControl(c.from) || hasControl(c.to)) return false
        return c.kind in kinds && c.confidence in CONFIDENCES
    }

    // ---- storing

    /**
     * Guesses of one utterance from its validated items: every occurrence of `from` in the CURRENT text is its own
     * guess (`nth` 0, 1, 2 …), at most [MAX_PER_ITEM] per item and [MAX_PER_UTTERANCE] per utterance, in order.
     */
    fun expand(wordStart: Int, text: String, items: List<CorrectionWire>): List<AiGuess> {
        val out = mutableListOf<AiGuess>()
        for (c in items) {
            val n = minOf(occ(text, c.from), MAX_PER_ITEM)
            for (nth in 0 until n) {
                if (out.size >= MAX_PER_UTTERANCE) return out
                out += AiGuess(wordStart, c.from, c.to, nth, c.kind, c.confidence, c.reason)
            }
        }
        return out
    }

    // ---- accepted AI pairs → 단어 등록 추천 (§4.5)

    /** What one accept applied (from the store). */
    data class Applied(val from: String, val to: String, val kind: String?, val source: String)

    /**
     * Pairs to record from one accept: only AI guesses (a glossary guess is already in the glossary), acceptable pairs,
     * once each. `name` → source `ai` (shown at once); other kinds → `edit` (shown from the second sighting).
     */
    fun termNotes(applied: List<Applied>): List<Pair<TermSuggestRules.Pair2, String>> =
        applied.filter { it.source == GuessRules.SOURCE_AI }
            .map { TermSuggestRules.Pair2(it.from.trim(), it.to.trim()) to (if (it.kind == "name") TermSuggestRules.SOURCE_AI else TermSuggestRules.SOURCE_EDIT) }
            .filter { TermSuggestRules.acceptable(it.first) }
            .distinctBy { it.first }

    // ---- screen

    const val BUTTON = "AI 보정(추측) 받기"

    sealed interface Button {
        data object Hidden : Button
        data class Disabled(val why: String) : Button
        data object Ready : Button
        data class Running(val label: String) : Button
    }

    data class Progress(val doneBatches: Int, val totalBatches: Int, val received: Int, val failedBatches: Int, val skippedLong: Int = 0)

    fun button(hasTranscript: Boolean, bridgeConfigured: Boolean, bridgeCorrect: Boolean, progress: Progress?): Button = when {
        !hasTranscript -> Button.Hidden
        !bridgeConfigured -> Button.Disabled("PC 브리지를 연결하면 사용할 수 있어요")
        !bridgeCorrect -> Button.Disabled("PC 브리지를 업데이트하면 사용할 수 있어요")
        progress != null -> Button.Running("AI 보정 받는 중 ${progress.doneBatches}/${progress.totalBatches}")
        else -> Button.Ready
    }

    /** "찾지 못했습니다" only when something was really checked: a run that sent nothing usable says just why. */
    fun doneMessage(p: Progress): String {
        val skips = listOfNotNull(
            if (p.failedBatches > 0) "${p.failedBatches}개 묶음은 검증에 실패해 건너뛰었습니다" else null,
            PolishRules.skippedLongNote(p.skippedLong),
        )
        val head = when {
            p.received > 0 -> "추측 ${p.received}건을 받았습니다 · 확인하고 수락한 것만 반영됩니다"
            p.totalBatches > p.failedBatches || skips.isEmpty() -> "고칠 만한 곳을 찾지 못했습니다"
            else -> null
        }
        return (listOfNotNull(head) + skips).joinToString(" · ")
    }

    fun errorMessage(detail: String) = "AI 보정을 멈췄습니다 · 다시 누르면 이어서 합니다 ($detail)"
}

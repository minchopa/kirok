package io.github.stopthinkingman.kirok.data.polish

import io.github.stopthinkingman.kirok.data.db.PolishedUtteranceEntity
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.PolishUtteranceWire
import io.github.stopthinkingman.kirok.util.Hashing

/** One utterance sent for polishing: [u] = stable utterance number, stored by [wordStart]. */
data class PolishItem(val u: Int, val wordStart: Int, val text: String)

/** What the transcript tab shows in "정리본" mode for one utterance. */
data class PolishedLine(val utterance: EffectiveUtterance, val text: String, val polished: Boolean)

/**
 * Pure rules of the read-only polished layer (V3_PLAUD_PLAN.md §6.4, §8.4). Search, Ask, summaries and SRT keep using
 * the effective (corrected) transcript; this layer is only displayed or exported on request.
 */
object PolishRules {
    const val BATCH_UTTERANCES = 40
    const val BATCH_CHARS = 6000
    /** Bridge hard limit for one request (an utterance longer than this is never sent). */
    const val BRIDGE_MAX_CHARS = 12000
    const val MIN_RATIO = 0.30
    const val MAX_RATIO = 1.20
    const val SHORT_SLACK = 4

    fun runes(s: String): Int = s.codePointCount(0, s.length)

    /** Hash of the effective utterance text the polish was made from; an edit afterwards shows the original again. */
    fun sourceHash(text: String): String = Hashing.sha256Hex(text).take(16)

    /**
     * Splits the utterances still needing a polish into batches of at most 40 utterances / 6000 chars (the CLI time
     * limit). Utterances already polished from the same text are skipped so an interrupted run resumes.
     */
    fun batches(list: List<EffectiveUtterance>, done: List<PolishedUtteranceEntity>): List<List<PolishItem>> {
        val todo = todo(list, done).filter { runes(it.text) <= BRIDGE_MAX_CHARS }
        val out = mutableListOf<List<PolishItem>>()
        var cur = mutableListOf<PolishItem>()
        var chars = 0
        for (u in todo) {
            val n = runes(u.text)
            if (cur.isNotEmpty() && (cur.size >= BATCH_UTTERANCES || chars + n > BATCH_CHARS)) {
                out += cur; cur = mutableListOf(); chars = 0
            }
            cur += PolishItem(u.n, u.wordStart, u.text)
            chars += n
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    private fun todo(list: List<EffectiveUtterance>, done: List<PolishedUtteranceEntity>): List<EffectiveUtterance> {
        val ok = done.associate { it.wordStart to it.sourceHash }
        return list.filter { it.text.isNotBlank() && ok[it.wordStart] != sourceHash(it.text) }
    }

    /** Utterances [batches] leaves out because the bridge refuses a text this long; the user is told how many. */
    fun skippedLong(list: List<EffectiveUtterance>, done: List<PolishedUtteranceEntity>): Int =
        todo(list, done).count { runes(it.text) > BRIDGE_MAX_CHARS }

    fun skippedLongNote(n: Int): String? = if (n > 0) "너무 긴 발화 ${n}개는 보내지 못했습니다" else null

    /** "만들었습니다" only when at least one batch of this run was stored. */
    fun doneMessage(p: PolishProgress): String {
        val notes = listOfNotNull(
            if (p.rejected > 0) "${p.rejected}개 묶음은 검증에 실패해 원문으로 둡니다" else null,
            skippedLongNote(p.skippedLong),
        )
        val head = when {
            p.totalBatches > p.rejected -> "정리본을 만들었습니다"
            notes.isEmpty() -> "새로 정리할 발화가 없습니다"
            else -> "정리본을 만들지 못했습니다"
        }
        return (listOf(head) + notes).joinToString(" · ")
    }

    /** Same rule as the bridge's `polish.RatioOK` (30 %–120 %, short utterances may gain a little punctuation). */
    fun ratioOk(orig: String, polished: String): Boolean {
        val o = runes(orig)
        val p = runes(polished)
        if (p == 0) return false
        var max = (o * MAX_RATIO).toInt()
        if (max < o + SHORT_SLACK && o < 20) max = o + SHORT_SLACK
        return p >= o * MIN_RATIO && p <= max
    }

    /**
     * App-side re-check of a batch result: the returned numbers must be exactly the sent set (no duplicates) and every
     * length within the ratio. Any violation drops the whole batch (null) and the originals stay.
     */
    fun validate(sent: List<PolishItem>, got: List<PolishUtteranceWire>): Map<Int, String>? {
        val want = sent.associate { it.u to it.text }
        val out = HashMap<Int, String>()
        for (g in got) {
            val orig = want[g.u] ?: return null
            if (g.u in out) return null
            val text = g.text.trim()
            if (!ratioOk(orig, text)) return null
            out[g.u] = text
        }
        return if (out.keys == want.keys) out else null
    }

    fun rows(recordingId: Long, sent: List<PolishItem>, result: Map<Int, String>, now: Long): List<PolishedUtteranceEntity> =
        sent.map { PolishedUtteranceEntity(recordingId, it.wordStart, result.getValue(it.u), sourceHash(it.text), now) }

    /** Display: polished text only where it was made from the current effective text. */
    fun display(list: List<EffectiveUtterance>, polished: List<PolishedUtteranceEntity>): List<PolishedLine> {
        val by = polished.associateBy { it.wordStart }
        return list.map { u ->
            val p = by[u.wordStart]?.takeIf { it.sourceHash == sourceHash(u.text) }
            PolishedLine(u, p?.text ?: u.text, p != null)
        }
    }

    /** Polished share (0..1) for the progress label. */
    fun coverage(list: List<EffectiveUtterance>, polished: List<PolishedUtteranceEntity>): Float =
        if (list.isEmpty()) 0f else display(list, polished).count { it.polished } / list.size.toFloat()

    /** Stable key per batch: the same batch text resubmitted after a restart hits the bridge's idempotent job. */
    fun idempotencyKey(audioSha: String, batch: List<PolishItem>): String =
        "$audioSha:polish-v1:" + Hashing.sha256Hex(batch.joinToString("\u0001") { "${it.u}\u0000${it.text}" }).take(16)

    fun wire(batch: List<PolishItem>) = batch.map { PolishUtteranceWire(it.u, it.text) }
}

/**
 * On-device "빠른 정리" for old/absent bridges (§6.4): removes a fixed list of fillers at the start/end of sentences and
 * immediately repeated words. Low quality but offline; display only, never stored.
 */
object QuickPolish {
    private val FILLERS = setOf("어", "어어", "음", "음음", "으음", "흠", "엄", "그니까", "저기", "에", "에이")
    /** Also ordinary words ("그 사람", "저 왔어요"): only fillers when punctuated ("그,") or next to another filler. */
    private val AMBIGUOUS = setOf("그", "저", "아", "뭐", "막", "이제")
    private val PUNCT = ".,!?…~·"

    private fun core(token: String) = token.trim(*PUNCT.toCharArray())
    private fun strong(token: String) = core(token).let { it.isNotEmpty() && it in FILLERS }
    private fun isFiller(token: String, neighbour: String?) = strong(token) ||
        (core(token) in AMBIGUOUS && (token.lastOrNull()?.let { it in PUNCT } == true || (neighbour != null && strong(neighbour))))
    private fun endsSentence(token: String) = token.isNotEmpty() && token.last() in ".!?…"

    fun clean(text: String): String {
        val tokens = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return text
        // 1) Sentences: drop leading and trailing filler tokens.
        val sentences = mutableListOf<MutableList<String>>(mutableListOf())
        for (t in tokens) {
            sentences.last() += t
            if (endsSentence(t)) sentences += mutableListOf<String>()
        }
        val kept = mutableListOf<String>()
        for (s in sentences) {
            if (s.isEmpty()) continue
            var a = 0
            var b = s.size
            while (a < b && isFiller(s[a], s.getOrNull(a - 1) ?: s.getOrNull(a + 1))) a++
            // Keep the sentence end punctuation of a dropped trailing filler on the previous word.
            var tail = ""
            while (b > a && isFiller(s[b - 1], s.getOrNull(b) ?: s.getOrNull(b - 2))) { if (tail.isEmpty()) tail = s[b - 1].takeLastWhile { it in PUNCT }; b-- }
            val part = s.subList(a, b).toMutableList()
            if (part.isNotEmpty() && tail.isNotEmpty() && part.last().lastOrNull() !in PUNCT.toList()) part[part.lastIndex] = part.last() + tail
            kept += part
        }
        // 2) Immediately repeated word ("저희가 저희가" → "저희가").
        val out = mutableListOf<String>()
        for (t in kept) {
            val prev = out.lastOrNull()
            if (prev != null && core(prev) == core(t) && core(t).isNotEmpty()) { out[out.lastIndex] = t; continue }
            out += t
        }
        val result = out.joinToString(" ").trim()
        return result.ifEmpty { text.trim() }
    }
}

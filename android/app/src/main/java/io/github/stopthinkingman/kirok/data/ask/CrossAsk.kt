package io.github.stopthinkingman.kirok.data.ask

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.tagList
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.AskCitation
import io.github.stopthinkingman.kirok.network.bridge.AskSourceWire
import kotlinx.serialization.Serializable
import java.time.Instant

/** Range of a multi-recording question (§6.7). Stored as `ask_threads.scopeJson`. */
@Serializable
data class CrossScope(
    val kind: String = ALL,
    val collectionId: Long? = null,
    val tag: String? = null,
    val days: Int? = null,
    val ids: List<Long> = emptyList(),
) {
    fun matches(r: RecordingEntity, nowMs: Long): Boolean = when (kind) {
        COLLECTION -> r.collectionId == collectionId
        TAG -> tag != null && tag in r.tagList
        RECENT -> days != null && (r.recordedAtMs ?: (r.dateAddedSec * 1000)) >= nowMs - days * 86_400_000L
        SELECTED -> r.id in ids
        else -> true
    }

    companion object {
        const val ALL = "all"
        const val COLLECTION = "collection"
        const val TAG = "tag"
        const val RECENT = "recent"
        const val SELECTED = "selected"
    }
}

/** One recording sent in a request: [ref] ↔ [recordingId] stays on the device. */
data class SentSource(
    val ref: String,
    val recordingId: Long,
    val title: String,
    /** Utterance numbers inside the excerpt (empty = summary only). */
    val excerptUs: Set<Int>,
    /** Excerpt or full summary sent → recorded in `ask_thread_sources` (deleting the recording deletes the answer). */
    val recorded: Boolean,
    val wire: AskSourceWire,
)

data class CrossPlan(val sources: List<SentSource>, val tokens: List<String>, val totalChars: Int) {
    val wire: List<AskSourceWire> get() = sources.map { it.wire }
    val recordedIds: List<Long> get() = sources.filter { it.recorded }.map { it.recordingId }
}

/** A citation after on-device validation; [ms] null = shown without a time (no jump). */
@Serializable
data class CrossCitation(
    val recordingId: Long,
    val title: String,
    val u: Int? = null,
    val ms: Long? = null,
    val label: String = "",
    val quote: String = "",
)

@Serializable
data class CrossAnswerJson(val citations: List<CrossCitation> = emptyList(), val followUps: List<String> = emptyList())

/** What the retriever reads of one recording. */
data class CrossDoc(val rec: RecordingEntity, val utterances: List<EffectiveUtterance>, val aliases: Map<String, String>, val summary: String?)

/**
 * On-device narrowing for "전체 녹음에 질문" (§6.7). Nothing here trusts the caller's list: deleted, excluded and
 * untranscribed recordings are filtered again at every step, so they can never reach the request (§9.8).
 */
object CrossAsk {
    const val TOP = 8
    const val OTHERS = 30
    const val EXCERPT_CHARS = 1500
    const val SUMMARY_CHARS = 1000
    const val TOTAL_CHARS = 60_000
    const val CONTEXT = 2
    const val MAX_CITATIONS = 6

    /** Particles stripped from search tokens; also used by `TermSuggestRules` (same list, same behaviour). */
    val JOSA = listOf(
        "에서는", "에게서", "으로는", "이라고", "라고", "까지는", "에서", "에게", "한테", "으로", "이랑", "하고", "부터", "까지", "처럼", "보다",
        "은", "는", "이", "가", "을", "를", "에", "로", "와", "과", "의", "도", "만", "랑",
    )
    private val ENDINGS = listOf("였지", "이었지", "었지", "했지", "인가", "인지", "할까", "나요", "가요", "죠", "지", "요")
    private val STOP = setOf("언제", "어디", "무엇", "뭐야", "누가", "어떻게", "얼마", "얼마나", "어떤", "그거", "이거", "저거", "있어", "했어", "알려줘", "정리해줘", "말해줘", "관련")

    fun eligible(r: RecordingEntity): Boolean = r.deletedAtMs == null && !r.askExcluded && !r.transcriptText.isNullOrBlank()

    /** Search tokens: 2+ chars, common particles/endings removed, interrogatives dropped. */
    fun tokens(question: String): List<String> =
        question.split(Regex("[^\\p{L}\\p{N}]+")).asSequence()
            .map { it.lowercase() }
            .map { w -> ENDINGS.firstOrNull { w.length - it.length >= 2 && w.endsWith(it) }?.let { w.dropLast(it.length) } ?: w }
            .map { w -> JOSA.firstOrNull { w.length - it.length >= 2 && w.endsWith(it) }?.let { w.dropLast(it.length) } ?: w }
            .filter { it.length >= 2 && it !in STOP }
            .distinct().take(12).toList()

    /** FTS4 OR-prefix expression (`"a*" OR "b*"`); null when there is nothing to search. */
    fun ftsAny(question: String): String? = tokens(question).takeIf { it.isNotEmpty() }?.joinToString(" OR ") { "\"$it*\"" }

    private fun score(d: CrossDoc, tokens: List<String>): Int {
        val hay = (listOfNotNull(d.rec.title, d.rec.displayName, d.rec.counterpart, d.summary) + d.utterances.map { it.text })
            .joinToString("\n").lowercase()
        return tokens.count { it in hay }
    }

    private fun recordedAt(r: RecordingEntity): Long = r.recordedAtMs ?: (r.dateAddedSec * 1000)

    /** Matching utterances ± [CONTEXT], formatted with stable numbers, cut to [EXCERPT_CHARS]. */
    fun excerpt(d: CrossDoc, tokens: List<String>): Pair<String, Set<Int>> {
        val list = d.utterances
        if (list.isEmpty()) return "" to emptySet()
        val hits = list.indices.filter { i -> tokens.any { list[i].text.lowercase().contains(it) } }
        val keep = sortedSetOf<Int>()
        hits.forEach { i -> (i - CONTEXT..i + CONTEXT).filter { it in list.indices }.forEach { keep += it } }
        val sb = StringBuilder()
        val us = mutableSetOf<Int>()
        var prev = -2
        for (i in keep) {
            val u = list[i]
            val who = u.speaker?.let { SpeakerLabels.display(it, d.aliases) + ": " }.orEmpty()
            val line = (if (prev >= 0 && i != prev + 1) "…\n" else "") + "[u${u.n} ${TranscriptFormatter.timestamp(u.startMs)}] $who${u.text.replace('\n', ' ')}\n"
            if (sb.length + line.length > EXCERPT_CHARS) {
                if (sb.isEmpty()) { sb.append(line.take(EXCERPT_CHARS)); us += u.n }
                break
            }
            sb.append(line); us += u.n; prev = i
        }
        return sb.toString().trimEnd() to us
    }

    /**
     * Builds the request: top [TOP] matching recordings with excerpts, then up to [OTHERS] other in-scope recordings
     * with title/date/first summary line only; no match at all → the [TOP] most recent with their summaries.
     * [hits] (FTS candidates) are re-filtered against [scope] membership and [eligible].
     */
    fun plan(question: String, inScope: List<CrossDoc>, hits: List<Long>): CrossPlan {
        val tokens = tokens(question)
        val pool = inScope.filter { eligible(it.rec) }
        val byId = pool.associateBy { it.rec.id }
        val ranked = hits.distinct().mapNotNull { byId[it] }
            .map { it to score(it, tokens) }.filter { it.second > 0 }
            .sortedWith(compareBy<Pair<CrossDoc, Int>>({ -it.second }, { -recordedAt(it.first.rec) }, { it.first.rec.id }))
            .map { it.first }
        val out = mutableListOf<SentSource>()
        var total = 0
        fun ref() = "r${out.size + 1}"
        fun title(r: RecordingEntity) = (r.title ?: r.displayName).take(200)
        fun date(r: RecordingEntity) = Instant.ofEpochMilli(recordedAt(r)).toString()
        val top = if (ranked.isNotEmpty()) ranked.take(TOP) else pool.sortedByDescending { recordedAt(it.rec) }.take(TOP)
        for (d in top) {
            val (ex, us) = if (ranked.isNotEmpty()) excerpt(d, tokens) else "" to emptySet()
            val summary = d.summary.orEmpty().take(SUMMARY_CHARS)
            val size = ex.length + summary.length
            if (total + size > TOTAL_CHARS) break
            total += size
            out += SentSource(ref(), d.rec.id, title(d.rec), us, recorded = ex.isNotEmpty() || summary.isNotEmpty(),
                wire = AskSourceWire(ref(), title(d.rec), date(d.rec), summary, ex))
        }
        val used = out.map { it.recordingId }.toSet()
        for (d in pool.filter { it.rec.id !in used }.sortedByDescending { recordedAt(it.rec) }.take(OTHERS)) {
            val first = d.rec.summaryFirstLine.orEmpty().take(200)
            if (total + first.length > TOTAL_CHARS) break
            total += first.length
            out += SentSource(ref(), d.rec.id, title(d.rec), emptySet(), recorded = false,
                wire = AskSourceWire(ref(), title(d.rec), date(d.rec), first, ""))
        }
        return CrossPlan(out, tokens, total)
    }

    private fun norm(s: String) = s.filter { !it.isWhitespace() && it !in "\"'“”‘’.,!?…" }

    /**
     * Response check (§6.7): the ref must be one we sent and still alive/not excluded ([alive]); the utterance must be in
     * the excerpt we sent and the quote near it, otherwise the citation is shown without a time. At most 6.
     */
    fun validate(
        citations: List<AskCitation>, plan: CrossPlan, utterancesOf: (Long) -> List<EffectiveUtterance>, alive: (Long) -> Boolean,
    ): List<CrossCitation> {
        val byRef = plan.sources.associateBy { it.ref }
        return citations.mapNotNull { c ->
            val src = c.ref?.let { byRef[it] } ?: return@mapNotNull null
            if (!alive(src.recordingId)) return@mapNotNull null
            val list = utterancesOf(src.recordingId)
            val u = c.u?.takeIf { it in src.excerptUs }
            val idx = u?.let { n -> list.indexOfFirst { it.n == n } }?.takeIf { it >= 0 }
            val near = idx != null && (c.quote.isBlank() || run {
                val q = norm(c.quote).take(12)
                q.isEmpty() || (idx - CONTEXT..idx + CONTEXT).any { i -> list.getOrNull(i)?.let { q in norm(it.text) } == true }
            })
            val utt = if (near) list[idx!!] else null
            CrossCitation(
                recordingId = src.recordingId, title = src.title, u = utt?.n, ms = utt?.startMs,
                label = utt?.let { TranscriptFormatter.timestamp(it.startMs) }.orEmpty(), quote = c.quote.take(200),
            )
        }.take(MAX_CITATIONS)
    }

    /** True when every recording whose content went out is still alive and not excluded (else the exchange is not kept). */
    fun stillAllowed(plan: CrossPlan, alive: (Long) -> Boolean): Boolean = plan.recordedIds.all(alive)

    /** History sent with a follow-up question, and the recordings whose content it carries. */
    data class History(val turns: List<io.github.stopthinkingman.kirok.network.bridge.AskTurn>, val inherited: Set<Long>)

    /**
     * Follow-up history (review P1, §6.7): an earlier answer is re-sent only when every recording it was built
     * from is still eligible (not deleted, not excluded from questions); otherwise that answer AND its question are
     * dropped. The recordings behind the kept answers are returned so the new answer records them too
     * (deleting/excluding any of them later also drops the new answer).
     */
    fun history(
        messages: List<io.github.stopthinkingman.kirok.data.db.AskThreadMessageEntity>, sourcesOf: (Long) -> List<Long>,
        eligible: (Long) -> Boolean, maxPairs: Int, maxText: Int,
    ): History {
        val kept = mutableListOf<Pair<io.github.stopthinkingman.kirok.data.db.AskThreadMessageEntity, List<Long>>>()
        var pendingQuestion: io.github.stopthinkingman.kirok.data.db.AskThreadMessageEntity? = null
        for (m in messages) {
            if (m.role == io.github.stopthinkingman.kirok.data.db.AskMessageEntity.ROLE_USER) { pendingQuestion = m; continue }
            val q = pendingQuestion ?: continue
            pendingQuestion = null
            val ids = sourcesOf(m.id)
            if (!ids.all(eligible)) continue
            kept += q to emptyList()
            kept += m to ids
        }
        val window = kept.takeLast(maxPairs * 2)
        return History(
            turns = window.map { (m, _) -> io.github.stopthinkingman.kirok.network.bridge.AskTurn(m.role, m.text.take(maxText)) },
            inherited = window.flatMap { it.second }.toSet(),
        )
    }
}

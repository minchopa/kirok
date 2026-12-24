package io.github.stopthinkingman.kirok.data.guess

import io.github.stopthinkingman.kirok.data.ask.CrossAsk

/**
 * Pure rules of "단어 등록 추천" (M2): `잘못 들린 말 → 올바른 말` pairs taken from manual corrections. The device has
 * no dictionary to tell a proper noun from a common word, so a pair from an edit must be seen twice before it is shown.
 */
object TermSuggestRules {
    data class Pair2(val misheard: String, val term: String)

    const val SOURCE_EDIT = "edit"
    const val SOURCE_REPLACE = "replace"
    const val SOURCE_AI = "ai"

    const val MAX_HUNKS = 3
    const val MAX_HUNK_CHARS = 20
    /** A name is a few words at most; a longer changed span is a rewritten phrase. */
    const val MAX_HUNK_TOKENS = 3
    const val MIN_LEN = 2
    const val MAX_LEN = 60
    /** Longer utterances are not diffed (LCS is quadratic). */
    private const val MAX_TOKENS = 400

    private val JOSA = CrossAsk.JOSA.sortedByDescending { it.length }

    private fun tokens(s: String) = s.split(Regex("\\s+")).filter { it.isNotEmpty() }

    /**
     * Changed spans between the original utterance and the corrected one (token LCS). Pairs only when the two share at
     * least one token (unless both are a single word), there are at most [MAX_HUNKS] changed spans, and every span has both sides non-empty, at most
     * [MAX_HUNK_TOKENS] tokens and [MAX_HUNK_CHARS] chars each; anything else (a whole sentence rewritten, words only
     * added or removed) gives no pairs.
     */
    fun pairsFromEdit(original: String, edited: String): List<Pair2> {
        val a = tokens(original)
        val b = tokens(edited)
        if (a == b || a.size > MAX_TOKENS || b.size > MAX_TOKENS) return emptyList()
        val n = a.size
        val m = b.size
        val lcs = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
        }
        val hunks = mutableListOf<Pair<List<String>, List<String>>>()
        var i = 0
        var j = 0
        val del = mutableListOf<String>()
        val ins = mutableListOf<String>()
        fun flush() {
            if (del.isNotEmpty() || ins.isNotEmpty()) hunks += del.toList() to ins.toList()
            del.clear(); ins.clear()
        }
        while (i < n || j < m) {
            when {
                i < n && j < m && a[i] == b[j] -> { flush(); i++; j++ }
                j < m && (i == n || lcs[i][j + 1] >= lcs[i + 1][j]) -> { ins += b[j]; j++ }
                else -> { del += a[i]; i++ }
            }
        }
        flush()
        // Nothing in common = the sentence was rewritten, not a word corrected (a one-word utterance is still a word).
        if (lcs[0][0] == 0 && (n > 1 || m > 1)) return emptyList()
        if (hunks.isEmpty() || hunks.size > MAX_HUNKS) return emptyList()
        val out = mutableListOf<Pair2>()
        for ((d, s) in hunks) {
            if (d.isEmpty() || s.isEmpty() || d.size > MAX_HUNK_TOKENS || s.size > MAX_HUNK_TOKENS) return emptyList()
            val p = trimPair(d.joinToString(" "), s.joinToString(" "))
            if (p.misheard.isEmpty() || p.term.isEmpty()) return emptyList()
            if (p.misheard.length > MAX_HUNK_CHARS || p.term.length > MAX_HUNK_CHARS) return emptyList()
            out += p
        }
        // Checked again after the edges were cut (M2.1 G): "거야." → "거야.!" is no pair at all.
        return out.distinct().filter(::acceptable)
    }

    /** Pairs of the new correction that the previous text of the same utterance did not already have. */
    fun newPairs(original: String, before: String, after: String): List<Pair2> {
        val had = pairsFromEdit(original, before).toSet()
        return pairsFromEdit(original, after).filter { it !in had }
    }

    fun pairFromReplace(find: String, replace: String): Pair2? {
        val f = trimEdges(find)
        val r = trimEdges(replace)
        if (f.isEmpty() || r.isEmpty()) return null
        return Pair2(f, r).takeIf(::acceptable)
    }

    /**
     * Cuts every leading and trailing char that is not a letter or digit (`"거야."` → `거야`, `"(벨로라)"` → `벨로라`).
     * Symbols inside stay: `A-1`, `K.TEST`.
     */
    fun trimEdges(s: String): String = s.trim { !it.isLetterOrDigit() }

    /** Edge punctuation off both sides, then a particle both sides end with ("민스가" → "민수가" gives 민스 → 민수). */
    private fun trimPair(misheard: String, term: String): Pair2 {
        var m = trimEdges(misheard)
        var t = trimEdges(term)
        val shared = JOSA.firstOrNull { j -> m.endsWith(j) && t.endsWith(j) && m.length - j.length >= MIN_LEN && t.length - j.length >= MIN_LEN }
        if (shared != null) { m = m.dropLast(shared.length); t = t.dropLast(shared.length) }
        return Pair2(m, t)
    }

    private fun norm(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()

    private fun stem(s: String): String = JOSA.firstOrNull { s.endsWith(it) && s.length > it.length }?.let { s.dropLast(it.length) } ?: s

    private fun digits(s: String) = s.filter { it.isDigit() }

    /**
     * A pair worth suggesting. Rejected: either side under [MIN_LEN] or over [MAX_LEN] chars (the glossary limit), the
     * same text, a difference of spaces / punctuation / case only, of a trailing particle only, a side without any
     * letter (numbers or symbols only), or different numbers.
     */
    fun acceptable(p: Pair2): Boolean {
        val m = p.misheard.trim()
        val t = p.term.trim()
        if (m.length !in MIN_LEN..MAX_LEN || t.length !in MIN_LEN..MAX_LEN) return false
        if (m == t) return false
        val nm = norm(m)
        val nt = norm(t)
        if (nm == nt) return false
        if (stem(nm) == stem(nt) || stem(nm) == nt || nm == stem(nt)) return false
        if (m.none { it.isLetter() } || t.none { it.isLetter() }) return false
        if (digits(m) != digits(t)) return false
        if (appended(m, t) || appended(t, m)) return false
        return true
    }

    /**
     * [longer] is [shorter] with something added after a symbol (`거야` → `거야._KTEST`, `회의` → `회의/메모`) or before
     * one: text was added next to the word, the word itself was not misheard.
     */
    private fun appended(shorter: String, longer: String): Boolean {
        if (longer.length <= shorter.length) return false
        if (longer.startsWith(shorter) && !longer[shorter.length].isLetterOrDigit()) return true
        if (longer.endsWith(shorter) && !longer[longer.length - shorter.length - 1].isLetterOrDigit()) return true
        return false
    }

    /** The one-time notice before the first registration from a suggestion (§5.2 ③). */
    const val NOTICE = "등록한 단어는 전사 정확도를 높이려고 선택한 전사 서비스(Gemini·MAI)와 PC 브리지로 전달됩니다. " +
        "이 기기 전사와 PC 로컬 전사에는 전달되지 않고, 전사 뒤 '추측 보정'으로 알려 드립니다."

    /** Snackbar question: `'민스' → '민수'를 용어집에 등록할까요?` (을/를 by the last syllable). */
    fun prompt(misheard: String, term: String): String {
        val last = term.lastOrNull()
        val josa = when {
            last == null || last !in '가'..'힣' -> "을(를)"
            (last - '가') % 28 == 0 -> "를"
            else -> "을"
        }
        return "'$misheard' → '$term'$josa 용어집에 등록할까요?"
    }

    /** Shown on screen: a find & replace (or AI) pair from its first sighting, an edit pair from the second. */
    fun visible(source: String, count: Int): Boolean = if (source == SOURCE_EDIT) count >= 2 else count >= 1
}

package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import kotlin.math.log10
import kotlin.math.sqrt

/** Long recordings go to MAI in pieces: when, and what is said about it. */
internal object MaiSplit {
    private const val MINUTE = 60_000L
    /** Up to here always whole. Above it a recording goes in pieces once it has failed whole, or is too large for one request. */
    const val WHOLE_MS = 7 * MINUTE
    /** At OpenRouter in pieces from the start above this. Whole is better while it works: one request, and speakers that hold throughout. */
    const val SPLIT_MS = 60 * MINUTE
    const val PIECE_MS = 5 * MINUTE
    const val PIECE_MAX_MS = 6 * MINUTE

    /** [failed]: it cannot go whole, or did and nothing usable came back, though it may have been paid for. */
    fun applies(provider: MaiProvider, durationMs: Long, failed: Boolean, splitMs: Long = SPLIT_MS): Boolean =
        durationMs > WHOLE_MS && (failed || provider == MaiProvider.OPENROUTER && durationMs > splitMs)

    fun progress(piece: Int, count: Int): String = "나눠 보내는 중 · ${count}개 중 ${piece + 1}번째"
    const val PREPARING = "나눠 보낼 오디오를 만드는 중"
    const val MATCHING = "전사는 끝났고, 화자를 맞추는 중입니다"
    const val AGAIN = "자동으로 다시 보내는 중"

    fun onlyTheRest(piece: Int, count: Int): String = "다시 시도하면 끝나지 않은 부분만 보냅니다(${count}개 중 ${piece + 1}번째부터)."
    const val IN_PIECES_NEXT = "다시 시도하면 녹음을 나눠 보냅니다."

    fun changed(done: Int): String =
        "녹음 파일이나 전사 모델이 바뀌어 이미 전사한 ${done}개 부분을 이어 쓸 수 없습니다. \"처음부터 다시\"를 누르면 전체를 다시 보내며 요금이 또 들 수 있습니다."
    const val UNREADABLE =
        "보낸 기록을 읽을 수 없어 이어서 보낼 수 없습니다. \"처음부터 다시\"를 누르면 전체를 다시 보내며 요금이 또 들 수 있습니다."
    const val ALL_EMPTY = "나눠 보낸 모든 부분의 전사 결과가 비었습니다. 녹음에 말소리가 있는지 확인하거나 다른 전사 엔진을 골라 주세요."
    const val NOT_SAVED = "전사 결과를 저장하지 못했습니다. 저장 공간을 확인해 주세요. 요금이 청구됐을 수 있습니다."
    /** Said of this request only: one before it may have been paid for. */
    const val NOT_SENT = "보낸 기록을 저장할 수 없어 이번에는 보내지 않았습니다. 이번 요청의 요금은 없습니다. 저장 공간을 확인한 뒤 다시 시도해 주세요."
    const val NOT_MATCHED = "나눠 보낸 부분의 화자를 서로 잇지 못했습니다"
}

/** Loudness of sound at 16 kHz in steps of 20 ms, collected while it is decoded. */
internal class SoundLevels {
    private var values = FloatArray(4096)
    private var count = 0
    private var sum = 0L
    private var filled = 0
    var samples = 0L
        private set

    fun add(sample: Short) {
        sum += sample.toLong() * sample
        samples++
        if (++filled == STEP) close()
    }

    /** One value per started step, in dB below full scale; never under [SILENCE]. */
    fun finish(): FloatArray {
        if (filled > 0) close()
        return values.copyOf(count)
    }

    private fun close() {
        if (count == values.size) values = values.copyOf(count * 2)
        val rms = sqrt(sum.toDouble() / filled) / 32768
        values[count++] = if (rms <= 0.0) SILENCE else maxOf(SILENCE, (20 * log10(rms)).toFloat())
        sum = 0
        filled = 0
    }

    companion object {
        const val STEP = 320
        /** Below this all is silence, digital or not: differences there mean nothing. */
        const val SILENCE = -70f
    }
}

/** Where a recording is cut: in the middle of a pause near each planned place. */
internal object SplitCuts {
    private const val RATE = 16_000L
    private const val STEP = SoundLevels.STEP
    private const val PER_SECOND = (RATE / STEP).toInt()
    const val SEARCH_S = 30
    /** 300 ms. */
    const val PAUSE_STEPS = 15
    /** What counts as quiet, above the floor of the place that is searched. */
    const val ABOVE_FLOOR_DB = 4f
    /** Less than this between loud and quiet: no pauses to tell from the rest. */
    const val MIN_SPREAD_DB = 6f

    /** [at]: a sample. [pause]: whether it lies in a pause, or only where it is least loud. */
    data class Cut(val at: Long, val pause: Boolean)

    fun count(samples: Long): Int = ceil(samples, MaiSplit.PIECE_MS * RATE / 1000).toInt().coerceAtLeast(1)

    /** The cuts between the pieces: one less than there are pieces, rising, no piece longer than the longest allowed. */
    fun find(levels: FloatArray, samples: Long): List<Cut> {
        val n = count(samples)
        val out = mutableListOf<Cut>()
        var before = 0
        for (i in 1 until n) {
            val planned = (i * samples / n / STEP).toInt()
            val longest = before + (MaiSplit.PIECE_MAX_MS / 1000).toInt() * PER_SECOND
            val cut = near(levels, planned - SEARCH_S * PER_SECOND, minOf(planned + SEARCH_S * PER_SECOND, longest), planned)
            before = (cut.at / STEP).toInt()
            out += cut
        }
        return out
    }

    /** The best place in the steps from [from] until [to]. */
    fun near(levels: FloatArray, from: Int, to: Int, planned: Int): Cut {
        val a = from.coerceAtLeast(1)
        val b = to.coerceAtMost(levels.size - 1)
        val sorted = levels.copyOfRange(a, b).also { it.sort() }
        val floor = sorted[sorted.size / 10]
        val loud = sorted[sorted.size * 9 / 10]
        if (loud - floor >= MIN_SPREAD_DB) longestPause(levels, a, b, floor + ABOVE_FLOOR_DB, planned)?.let { return Cut(it.toLong() * STEP, true) }
        return Cut(quietest(levels, a, b, planned).toLong() * STEP, false)
    }

    /** The middle of the longest run under [limit]; of equal ones the nearest to [planned]. */
    private fun longestPause(levels: FloatArray, from: Int, to: Int, limit: Float, planned: Int): Int? {
        var best: Int? = null
        var length = PAUSE_STEPS - 1
        var start = from
        for (i in from..to) {
            if (i < to && levels[i] <= limit) continue
            val middle = start + (i - start) / 2
            if (i - start > length || i - start == length && best != null && kotlin.math.abs(middle - planned) < kotlin.math.abs(best - planned)) {
                best = middle
                length = i - start
            }
            start = i + 1
        }
        return best
    }

    /** The middle of the 300 ms with the least energy. */
    private fun quietest(levels: FloatArray, from: Int, to: Int, planned: Int): Int {
        fun energy(i: Int) = Math.pow(10.0, levels[i] / 10.0)
        var best = from
        var least = Double.MAX_VALUE
        for (i in from..to - PAUSE_STEPS) {
            var e = 0.0
            for (k in i until i + PAUSE_STEPS) e += energy(k)
            if (e < least || e == least && kotlin.math.abs(i - planned) < kotlin.math.abs(best - planned)) { least = e; best = i }
        }
        return best + PAUSE_STEPS / 2
    }

    /** At least this much has to stand out for a piece to count as one with sound. */
    const val SOUND_STEPS = PER_SECOND / 2
    const val FAINT_DB = -60f
    const val STANDS_OUT_DB = 10f
    /** A steady tone or noise this loud is sound although nothing stands out of it. */
    const val STEADY_DB = -45f

    /**
     * Is there anything to transcribe in the steps from [from] until [to]? It only matters when the server gives nothing back,
     * so in doubt it is sound.
     */
    fun hasSound(levels: FloatArray, from: Int, to: Int): Boolean {
        val sorted = levels.copyOfRange(from, to).also { it.sort() }
        if (sorted.isEmpty()) return false
        if (sorted[sorted.size / 2] > STEADY_DB) return true
        val limit = maxOf(FAINT_DB, sorted[sorted.size / 10] + STANDS_OUT_DB)
        return sorted.count { it > limit } >= SOUND_STEPS
    }

    private fun ceil(a: Long, b: Long) = (a + b - 1) / b
}

/** The answers of all pieces as one transcript. */
internal object SplitJoin {
    /** [startMs] and [endMs] in the whole recording. */
    class Part(val startMs: Long, val endMs: Long, val sound: Boolean, val text: String, val words: List<TranscriptWord>)

    /** The labels of two pieces do not mean the same people. Only one piece with any needs no matching. */
    fun needsMatch(parts: List<Part>): Boolean = parts.count { p -> p.words.any { it.speaker != null } } > 1

    /** [speakers]: one for each word of each part, good for the whole recording; null: none. Null: every piece came back empty. */
    fun join(parts: List<Part>, speakers: List<List<String?>>?, engine: String, costMicros: Long?): Transcript? {
        if (parts.all { it.empty }) return null
        val timed = parts.any { it.words.isNotEmpty() }
        val texts = mutableListOf<String>()
        val words = mutableListOf<TranscriptWord>()
        var i = 0
        while (i < parts.size) {
            val p = parts[i]
            if (p.empty) {
                var last = i
                while (last + 1 < parts.size && parts[last + 1].empty && parts[last + 1].sound == p.sound) last++
                val note = note(p.startMs, parts[last].endMs, p.sound)
                texts += note
                // A little later than the piece starts, so that it does not run on from the words before it.
                if (timed) words += TranscriptWord(note, p.startMs + NOTE_AFTER_MS, p.startMs + NOTE_AFTER_MS + 1000)
                i = last + 1
                continue
            }
            texts += p.text.ifBlank { Transcript.joinWords(p.words.map { it.text }) }
            words += if (timed && p.words.isEmpty()) listOf(TranscriptWord(p.text, p.startMs, p.endMs))
                else p.words.mapIndexed { k, w ->
                    // Said to go past the cut, it would come after the first word of the next piece.
                    val from = (w.startMs + p.startMs).coerceIn(p.startMs, p.endMs)
                    TranscriptWord(w.text, from, (w.endMs + p.startMs).coerceIn(from, p.endMs), speakers?.get(i)?.get(k))
                }
            i++
        }
        return Transcript(texts.joinToString(" "), words, diarized = words.any { it.speaker != null }, engine = engine, usageMicros = costMicros)
    }

    private val Part.empty get() = text.isBlank() && words.all { it.text.isBlank() }

    private const val NOTE_AFTER_MS = 5_000L
    private const val SILENT = "소리가 거의 없어 전사할 내용이 없었습니다"
    private const val EMPTY = "소리가 있지만 전사 결과가 비었습니다"
    private val NOTE = Regex("\\[[0-9:]+~[0-9:]+ (?:$SILENT|$EMPTY)]")

    private fun note(from: Long, to: Long, sound: Boolean) = "[${clock(from)}~${clock(to)} ${if (sound) EMPTY else SILENT}]"

    /** Written by the app, not said by anyone: it gets no speaker. */
    fun isNote(word: String): Boolean = NOTE.matches(word)

    private fun clock(ms: Long): String {
        val s = ms / 1000
        val rest = "%02d".format(java.util.Locale.ROOT, s % 60)
        return if (s < 3600) "${s / 60}:$rest" else "${s / 3600}:${"%02d".format(java.util.Locale.ROOT, s / 60 % 60)}:$rest"
    }
}

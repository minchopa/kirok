package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.voice.ChunkSpeakers
import io.github.stopthinkingman.kirok.voice.ChunkSpeakers.Chunk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class ChunkSpeakersTest {
    /** [deg]: the voice as an angle, so that two voices are alike by the cosine between them (28° is 0.88). */
    private class Said(val label: String?, val deg: Int, val sec: Int)

    private val voiceAt = HashMap<Long, Int>()
    private var asked = 0

    /** Turns with a second between them, in words of half a second. */
    private fun chunk(index: Int, vararg said: Said): Chunk {
        val start = index * CHUNK; var at = 0L
        val words = said.flatMap { s ->
            val from = at; at += s.sec * 1000 + 1000
            for (t in from until at) if (t % 100 == 0L) voiceAt[start + t] = s.deg
            (from until from + s.sec * 1000 step 500).map { TranscriptWord("w", it, it + 500, s.label) }
        }
        return Chunk(start, words)
    }

    private fun match(vararg chunks: Chunk, people: Int = 0, limits: ChunkSpeakers.Limits = ChunkSpeakers.Limits()) = runBlocking {
        ChunkSpeakers.match(chunks.toList(), people, limits) { from, to ->
            asked++
            assertTrue("a stretch the app can cut", to - from in 1_000..10_000)
            val rad = Math.toRadians(voiceAt.getValue((from + to) / 2 / 100 * 100).toDouble())
            floatArrayOf(cos(rad).toFloat(), sin(rad).toFloat())
        }
    }

    /** The speakers of one chunk in the order of its turns. */
    private fun List<TranscriptWord>?.of(chunk: Int) = this!!.filter { it.startMs / CHUNK == chunk.toLong() }
        .fold(listOf<String?>()) { l, w -> if (l.isNotEmpty() && l.last() == w.speaker) l else l + w.speaker }

    @Test fun oneNumberForOnePersonInTheWholeRecording() {
        val got = match(chunk(0, Said("speaker_1", 0, 8), Said("speaker_2", 90, 8)), chunk(1, Said("speaker_1", 92, 8), Said("speaker_2", 3, 8)))
        assertEquals(listOf("speaker_1", "speaker_2"), got.of(0))
        assertEquals(listOf("speaker_2", "speaker_1"), got.of(1))
        assertEquals("times of the recording", CHUNK, got!!.first { it.startMs >= CHUNK }.startMs)
    }

    @Test fun tenChunksOfThreePeopleAreThreePeople() {
        val r = Random(3)
        val chunks = (0 until 10).map { c -> val n = listOf("a", "b", "c").shuffled(r); chunk(c, *listOf(0, 60, 120).shuffled(r).map { Said(n[it / 60], it + r.nextInt(6), 9) }.toTypedArray()) }
        assertEquals(3, match(*chunks.toTypedArray())!!.map { it.speaker }.distinct().size)
    }

    @Test fun twoOfOneChunkStayTwo() =
        assertEquals("however alike", listOf("speaker_1", "speaker_2"), match(chunk(0, Said("a", 0, 8), Said("b", 1, 8))).of(0))

    @Test fun notAlikeEnoughIsSomebodyElse() {
        assertEquals("29 degrees, 0.875", 2, match(chunk(0, Said("a", 0, 8)), chunk(1, Said("a", 29, 8)))!!.map { it.speaker }.distinct().size)
        assertEquals("27 degrees, 0.891", 1, match(chunk(0, Said("a", 0, 8)), chunk(1, Said("a", 27, 8)))!!.map { it.speaker }.distinct().size)
    }

    @Test fun inDoubtItIsSomebodyElse() {
        // 10 and -12 degrees from the one in the other chunk: 0.985 and 0.978.
        val got = match(chunk(0, Said("a", 10, 8), Said("b", -12, 8)), chunk(1, Said("a", 0, 8)))
        assertEquals(3, got!!.map { it.speaker }.distinct().size)
    }

    @Test fun aSpeakerTooShortToCompareLosesTheLabelNotTheWords() {
        val chunks = arrayOf(chunk(0, Said("a", 0, 8), Said("b", 90, 2), Said("a", 0, 8)), chunk(1, Said("b", 0, 8)))
        val got = match(*chunks)
        assertEquals(listOf("speaker_1", null, "speaker_1"), got.of(0))
        assertEquals(listOf("speaker_1"), got.of(1))
        assertEquals(chunks.sumOf { it.words.size }, got!!.size)
    }

    @Test fun aWrongTurnBetweenRightOnesDoesNotSpeakForTheLabel() {
        val turns = listOf(0, 0, 90, 0, 0, 0).map { Said("a", it, 5) }.toTypedArray()
        val got = match(chunk(0, *turns), chunk(1, Said("a", 90, 8), Said("b", 1, 8)))
        assertEquals("the whole label is the one who says most", listOf("speaker_1"), got.of(0))
        assertEquals(listOf("speaker_2", "speaker_1"), got.of(1))
    }

    @Test fun aLabelOfTwoVoicesIsNobody() {
        val b = Said("b", 180, 9)
        val got = match(chunk(0, Said("a", 0, 9), b, Said("a", 90, 9), b, Said("a", 0, 9), b, Said("a", 90, 9), b, Said("a", 0, 9)), chunk(1, Said("a", 0, 80)))
        assertEquals("three of five is not sure", listOf(null, "speaker_1", null, "speaker_1", null, "speaker_1", null, "speaker_1", null), got.of(0))
        assertEquals(listOf("speaker_2"), got.of(1))
    }

    @Test fun theUsersNumberEndsTheJoiningAndNeverForcesIt() {
        val alike = arrayOf(chunk(0, Said("a", 0, 8)), chunk(1, Said("a", 20, 8)))
        assertEquals("the user says two", 2, match(*alike, people = 2)!!.map { it.speaker }.distinct().size)
        assertEquals(1, match(*alike)!!.map { it.speaker }.distinct().size)
        assertEquals("not alike", 2, match(chunk(0, Said("a", 0, 8)), chunk(1, Said("a", 90, 8)), people = 1)!!.map { it.speaker }.distinct().size)
    }

    @Test fun nothingToCompareIsNoResult() {
        assertNull(match())
        assertNull("no speakers", match(chunk(0, Said(null, 0, 20))))
        assertNull("too short", match(chunk(0, Said("a", 0, 4)), chunk(1, Said("a", 0, 4))))
        assertNull("most of the speech without a speaker", match(chunk(0, Said("a", 0, 7)), chunk(1, *Array(5) { Said(if (it % 2 == 0) "a" else "b", 0, 2) })))
        assertNull("no vectors", runBlocking { ChunkSpeakers.match(listOf(chunk(0, Said("a", 0, 20)))) { _, _ -> null } })
    }

    @Test fun moreThanThreePeopleBeyondTheFullestChunkIsNoResult() {
        fun strangers(n: Int) = Array(n) { chunk(it, Said("a", it * 36, 8)) }
        assertEquals("one heard, three more", 4, match(*strangers(4))!!.map { it.speaker }.distinct().size)
        assertNull("four more", match(*strangers(5)))
        val two = chunk(4, Said("a", 144, 8), Said("b", 108, 8))
        assertEquals("two heard, three more", 5, match(*strangers(4), two)!!.map { it.speaker }.distinct().size)
    }

    @Test fun moreThanThirtyPercentWithoutASpeakerIsNoResult() {
        // 15 turns of 2 s are too short to compare, 14 of 5 s are not: 30 s of 100 s.
        val c = chunk(0, *Array(29) { if (it % 2 == 0) Said("b", 90, 2) else Said("a", 0, 5) }, Said(null, 0, 60))
        val got = match(c)!!
        assertEquals("exactly 30 percent", 30_000L, got.zip(c.words).filter { (w, was) -> was.speaker != null && w.speaker == null }.sumOf { (w, _) -> w.endMs - w.startMs })
        val less = c.words.indexOfLast { it.speaker == "a" }
        assertNull("half a second less of the other", match(Chunk(0, c.words.filterIndexed { i, _ -> i != less })))
    }

    @Test fun wordsWithoutASpeakerStayWithoutOne() =
        assertEquals(listOf("speaker_1", null, "speaker_2"), match(chunk(0, Said("a", 0, 8), Said(null, 0, 3), Said("b", 90, 8))).of(0))

    /** The order of the chunks, the names in them and what was compared first must not matter. */
    @Test fun theOrderChangesNothing() {
        repeat(200) { n ->
            val r = Random(n); voiceAt.clear()
            val people = List(2 + r.nextInt(4)) { r.nextInt(180) }
            val chunks = (0 until 2 + r.nextInt(6)).map { c ->
                chunk(c, *Array(12) { r.nextInt(people.size).let { p -> Said("speaker_$p", people[p] + r.nextInt(25), 3 + r.nextInt(8)) } })
            }
            val again = chunks.shuffled(r).map { c ->
                val names = c.words.mapNotNull { it.speaker }.distinct().let { it.zip(it.shuffled(r)).toMap() }
                Chunk(c.startMs, c.words.map { it.copy(speaker = names[it.speaker]) })
            }
            val any = ChunkSpeakers.Limits(maxExtra = 99, maxLostPercent = 100)
            assertEquals("round $n", match(*chunks.toTypedArray(), limits = any), match(*again.toTypedArray(), limits = any))
        }
    }

    @Test fun oneSpeakerCostsLittleMoreThanTheLimit() {
        match(chunk(0, *Array(40) { Said("a", 0, 6) }))
        assertTrue("$asked stretches of 5.4 s for 50 s", asked in 9..11)
    }

    /** The two minutes are the caller's: between two stretches the work ends. */
    @Test fun cancellingStopsBeforeTheNextStretch() {
        var n = 0
        val c = chunk(0, *Array(10) { Said("a", 0, 6) })
        try {
            runBlocking { coroutineScope { val all = this; ChunkSpeakers.match(listOf(c)) { _, _ -> n++; all.cancel(); floatArrayOf(1f, 0f) } } }
            throw AssertionError("went on")
        } catch (e: CancellationException) {
            assertEquals(1, n)
        }
    }

    private companion object { const val CHUNK = 300_000L }
}

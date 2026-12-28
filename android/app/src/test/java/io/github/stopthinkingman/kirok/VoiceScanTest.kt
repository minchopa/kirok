package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.voice.SegmentPicker.SpeakerSegments
import io.github.stopthinkingman.kirok.voice.SegmentPicker.TimeSpan
import io.github.stopthinkingman.kirok.voice.VoiceScan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.15.2: a long recording kept no voice at all when the 30 seconds were over. */
class VoiceScanTest {
    private fun person(id: String, vararg seconds: Int) = SpeakerSegments(id, seconds.mapIndexed { i, s -> TimeSpan(id, i * 60_000L, i * 60_000L + s * 1000L) }, seconds.sum() * 1000L)
    private val three = listOf(person("A", 5, 5), person("B", 5, 5), person("C", 5, 5))

    private class Run(val complete: Boolean?, val stored: List<String>)
    /** Every piece of sound takes [each] seconds. */
    private fun run(people: List<SpeakerSegments>, each: Int, limit: Int = 30, broken: Set<String> = emptySet(), stopAt: Int = Int.MAX_VALUE): Run = runBlocking {
        var now = 0
        val stored = mutableListOf<String>()
        val complete = try {
            VoiceScan.run(people, { now < limit }, { s ->
                now += each
                if (now >= stopAt) throw CancellationException("worker stopped")
                if (s.speaker in broken) null else VoiceScan.Piece(floatArrayOf(1f, 0f), "mic")
            }) { sp, v -> stored += "$sp:${v.speechMs / 1000}s/${v.segments}" }
        } catch (_: CancellationException) { null }
        Run(complete, stored)
    }

    @Test fun whoIsDoneBeforeTheTimeIsUpStays() {
        assertEquals(listOf("A:10s/2", "B:10s/2", "C:10s/2"), run(three, 1).also { assertTrue(it.complete!!) }.stored)
        assertEquals("the third one is left out, not all three", listOf("A:10s/2", "B:10s/2"), run(three, 7).also { assertFalse(it.complete!!) }.stored.take(2))
        assertEquals(emptyList<String>(), run(three, 1, limit = 0).stored)
    }

    @Test fun aSpeakerThatWasCutOffNeedsEnoughSpeech() {
        assertEquals("5 s are too little", listOf("A:10s/2"), run(three, 10).stored)
        assertEquals("20 s are enough", listOf("A:20s/2"), run(listOf(person("A", 10, 10, 10)), 15).stored)
        assertEquals("nobody", emptyList<String>(), run(three, 40).stored)
    }

    @Test fun aStoppedWorkerKeepsWhatWasDone() {
        val r = run(three, 5, stopAt = 15)
        assertEquals(null to listOf("A:10s/2"), r.complete to r.stored)
    }

    @Test fun whatCannotBeReadIsPassedBy() {
        assertEquals(listOf("A:10s/2", "C:10s/2"), run(three, 1, broken = setOf("B")).stored)
        assertTrue(run(emptyList(), 1).complete!!)
    }
}

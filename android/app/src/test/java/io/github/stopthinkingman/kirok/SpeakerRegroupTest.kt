package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules.Segment
import io.github.stopthinkingman.kirok.network.stt.ondevice.SpeakerRegroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class SpeakerRegroupTest {
    /** Voices as angles: 0° and 30° are one person (0.87), 0° and 60° are two (0.5). */
    private fun voice(deg: Int) = Math.toRadians(deg.toDouble()).let { floatArrayOf(cos(it).toFloat(), sin(it).toFloat()) }
    private var at = 0L
    private fun talk(sec: Double, by: Int) = Segment(at, at + (sec * 1000).toLong(), by).also { at = it.endMs + 300 }
    private fun run(count: Int = 0, vararg said: Triple<Double, Int, Int>): List<Int> {
        at = 0
        val segs = said.map { talk(it.first, it.second) }
        val deg = segs.indices.associate { segs[it].startMs to said[it].third }
        val out = SpeakerRegroup.regroup(segs, count) { voice(deg.getValue(it.startMs)) }
        assertEquals("times stay", segs.map { it.startMs to it.endMs }, out.map { it.startMs to it.endMs })
        return out.map { it.speakerId }
    }
    private fun groups(ids: List<Int>) = ids.map { ids.indexOf(it) }

    @Test fun onePersonSplitInTwoComesTogether() =
        assertEquals(listOf(0, 1, 0, 1), groups(run(0, Triple(12.0, 0, 0), Triple(12.0, 1, 90), Triple(12.0, 2, 20), Triple(12.0, 1, 95))))

    @Test fun aMixedGroupIsTakenApart() =
        assertEquals(listOf(0, 1, 0, 1), groups(run(0, Triple(12.0, 0, 0), Triple(12.0, 1, 90), Triple(12.0, 2, 5), Triple(12.0, 2, 85))))

    @Test fun differentPeopleStayApart() =
        assertEquals(listOf(0, 1), groups(run(0, Triple(12.0, 0, 0), Triple(12.0, 0, 60))))

    @Test fun aVoiceWithHardlyAnySpeechIsNotAnotherPerson() =
        assertEquals(listOf(0, 1, 1), groups(run(0, Triple(30.0, 0, 0), Triple(30.0, 1, 90), Triple(4.0, 2, 140))))

    @Test fun aShortRecordingKeepsItsTwoPeople() =
        assertEquals(listOf(0, 1), groups(run(0, Triple(6.0, 0, 0), Triple(4.0, 1, 90))))

    @Test fun shortStretchesFollowTheVoiceOrTheirNeighbour() =
        assertEquals("1.5 s by voice, 0.5 s by time", listOf(0, 1, 0, 1), groups(run(0, Triple(12.0, 0, 0), Triple(12.0, 1, 90), Triple(1.5, 1, 10), Triple(12.0, 1, 90)))
            .also { assertEquals(listOf(0, 1, 1), groups(run(0, Triple(12.0, 0, 0), Triple(12.0, 1, 90), Triple(0.5, 0, 0)))) })

    @Test fun theUsersNumberOfPeopleCounts() {
        assertEquals("three voices, two people", 2, run(2, Triple(12.0, 0, 0), Triple(12.0, 1, 50), Triple(12.0, 2, 170)).distinct().size)
        assertEquals("alike, but the user knows better", 2, run(2, Triple(12.0, 0, 0), Triple(12.0, 1, 20)).distinct().size)
        assertEquals("without a number", 1, run(0, Triple(12.0, 0, 0), Triple(12.0, 1, 20)).distinct().size)
    }

    @Test fun joiningNeverGoesBelowTheUsersNumber() {
        assertEquals("little speech each", 2, run(2, Triple(6.0, 0, 0), Triple(6.0, 1, 20)).distinct().size)
        assertEquals("one of three hardly speaks", 3, run(3, Triple(30.0, 0, 0), Triple(30.0, 1, 90), Triple(4.0, 2, 110)).distinct().size)
        assertEquals("eight people", 8, run(8, *(0 until 16).map { Triple(12.0, 0, (it % 8) * 12) }.toTypedArray()).distinct().size)
        val r = java.util.Random(7)
        repeat(300) { n ->
            val people = 2 + r.nextInt(7)
            val said = (0 until people * 3).map { Triple(3.0 + r.nextInt(12), 0, (it % people) * 9 + r.nextInt(5)) }
            assertEquals("round $n", people, run(people, *said.toTypedArray()).distinct().size)
        }
    }

    @Test fun morePeopleThanVoicesGivesAsManyAsThereAre() {
        assertEquals("two stretches cannot be five people", 2, run(5, Triple(6.0, 0, 0), Triple(6.0, 0, 3)).distinct().size)
        assertEquals("under two seconds nothing shapes a voice", 2, run(3, Triple(6.0, 0, 0), Triple(6.0, 1, 90), Triple(1.5, 1, 45)).distinct().size)
        assertEquals("one and the same sound is one person", 1, run(2, Triple(6.0, 0, 0), Triple(6.0, 0, 0)).distinct().size)
    }

    @Test fun nothingToGoByLeavesItAsItWas() {
        at = 0; val s = listOf(talk(0.4, 0), talk(0.6, 1))
        assertSame(s, SpeakerRegroup.regroup(s) { error("too short to ask") })
        at = 0; val t = listOf(talk(5.0, 0), talk(5.0, 1))
        assertSame(t, SpeakerRegroup.regroup(t) { null })
        assertEquals(emptyList<Segment>(), SpeakerRegroup.regroup(emptyList()) { null })
    }

    @Test(timeout = 20_000) fun threeHoursOfTurnsAreQuick() {
        at = 0; val s = (0 until 2000).map { talk(3.0 + it % 4, it % 7) }
        val r = java.util.Random(1)
        val v = (0 until 3).map { FloatArray(192) { r.nextGaussian().toFloat() } }
        val out = SpeakerRegroup.regroup(s) { x -> v[s.indexOf(x) % 3].map { it + r.nextGaussian().toFloat() * .3f }.toFloatArray() }
        assertEquals(3, out.map { it.speakerId }.distinct().size)
    }
}

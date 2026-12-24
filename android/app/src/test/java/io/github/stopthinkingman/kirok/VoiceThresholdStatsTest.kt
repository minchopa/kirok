package io.github.stopthinkingman.kirok

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** The measurement tool itself: right counts, and nothing in its output but counts and numbers. */
class VoiceThresholdStatsTest {
    private fun v(person: Int, recording: Int, degrees: Double, consistency: Double = 0.9, speechMs: Long = 20_000) =
        VoiceThresholdStats.Voice(person, recording, "m", "mic", Math.toRadians(degrees).let { floatArrayOf(cos(it).toFloat(), sin(it).toFloat()) }, speechMs, consistency)

    private fun row(report: List<String>, min: String, margin: String) = report.single { it.startsWith("mic|min=$min|margin=$margin|") }.substringAfter("margin=$margin|")

    @Test fun twoPeopleFarApart() {
        val r = VoiceThresholdStats.report(listOf(v(1, 1, 0.0), v(1, 2, 5.0), v(2, 3, 90.0), v(2, 4, 95.0)))
        assertEquals("mic|voices=4|people=2|recordings=4|with_other_recording=4", r[0])
        assertEquals("right=4|wrong=0|wrong_without_profile=0|of=4", row(r, "0.75", "0.15"))
    }

    @Test fun lookAlikesAreCountedAsWrong() {
        // Person 2 has only this recording and sounds like person 1, so each of the two would also take the other's voice.
        val r = VoiceThresholdStats.report(listOf(v(1, 1, 0.0), v(1, 2, 5.0), v(2, 3, 3.0)))
        assertEquals("right=0|wrong=1|wrong_without_profile=3|of=3", row(r, "0.75", "0.15"))
    }

    @Test fun shortOrMixedVoicesAreNotTaken() {
        val r = VoiceThresholdStats.report(listOf(v(1, 1, 0.0, consistency = 0.5), v(1, 2, 5.0, speechMs = 5_000)))
        assertEquals("right=0|wrong=0|wrong_without_profile=0|of=0", row(r, "0.60", "0.05"))
    }

    @Test fun theReportHasOnlyCountsAndNumbers() {
        val r = VoiceThresholdStats.report(listOf(v(71, 9001, 0.0), v(71, 9002, 5.0), v(82, 9003, 90.0)))
        for (line in r) assertTrue(line, Regex("mic\\|[a-z_=|:. 0-9-]*").matches(line))
        assertTrue("no person or recording number", r.none { Regex("71|82|900[123]").containsMatchIn(it) })
    }
}

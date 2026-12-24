package io.github.stopthinkingman.kirok

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** The measurement tool: who is compared with whom, and what counts as wrong. */
class VoiceAcceptStatsTest {
    private fun s(person: Int, clip: Int, degrees: Double, channel: String = "mic", sex: String = "M") =
        VoiceAcceptStats.Segment(person, sex, clip, channel, 6_000, Math.toRadians(degrees).let { floatArrayOf(cos(it).toFloat(), sin(it).toFloat()) })

    private fun person(id: Int, degrees: Double, channel: String = "mic", sex: String = "M") = (0..3).map { s(id, it, degrees + it / 2, channel, sex) }
    private fun line(segments: List<VoiceAcceptStats.Segment>, key: String) = VoiceAcceptStats.report(VoiceAcceptStats.voices(segments, 2)).single { key in it }
    private fun value(line: String, name: String) = line.split('|').single { it.startsWith("$name=") }.substringAfter('=')

    @Test fun recordingsArePutTogetherFromWholeGroups() {
        val v = VoiceAcceptStats.voices((0..4).map { s(1, it, 0.0) }, 2)
        assertEquals(listOf(0, 1), v.map { it.recording }); assertEquals(12_000L, v[0].ms); assertEquals(2, v[0].segments)
    }

    @Test fun peopleFarApartAreAllRight() {
        val l = line(person(1, 0.0) + person(2, 90.0, sex = "F"), "profile=mic|voice=mic|samples=one")
        assertEquals("4/4", value(l, "stored_right")); assertEquals("0/4", value(l, "stored_wrong")); assertEquals("0/4", value(l, "stored_wrong_unknown_person"))
        assertEquals("0", value(l, "other_at_or_over_limit")); assertEquals("0", value(l, "other_same_sex"))
    }

    @Test fun aLookAlikeIsSeenBeforeTheMarginAndForAnUnknownPerson() {
        val l = line(person(1, 0.0) + person(2, 10.0), "profile=mic|voice=mic|samples=many")
        assertTrue(value(l, "other_max").toDouble() > 0.98); assertEquals("4", value(l, "other_at_or_over_limit"))
        // The margin saves the known person; nobody is there to save the unknown one.
        assertEquals("0/4", value(l, "stored_wrong")); assertEquals("4/4", value(l, "stored_wrong_unknown_person"))
    }

    @Test fun higherLimitsAndNamesAreCountedApart() {
        fun at95(other: Double) = VoiceAcceptStats.report(VoiceAcceptStats.voices(person(1, 0.0) + person(2, other), 2), listOf(0.95)).single { "profile=mic|voice=mic|samples=many" in it }
        assertTrue(at95(90.0).endsWith("|at_0.9500:right=4,wrong=0,wrong_unknown_person=0"))
        // 20 degrees apart: 0.940, enough for a name and a sample, not for 0.95.
        val l = at95(20.0)
        assertEquals("4/4", value(l, "stored_wrong_unknown_person")); assertEquals("4/4", value(l, "named_wrong_unknown_person"))
        assertEquals("0/4", value(l, "named_wrong")); assertTrue(l, l.endsWith("|at_0.9500:right=0,wrong=0,wrong_unknown_person=0"))
        // 50 degrees: 0.643, a name but no sample.
        val far = line(person(1, 0.0) + person(2, 50.0), "profile=mic|voice=mic|samples=many")
        assertEquals("0/4", value(far, "stored_wrong_unknown_person")); assertEquals("4/4", value(far, "named_wrong_unknown_person"))
    }

    @Test fun anotherChannelIsNeverStoredAndNeverComparedWithItself() {
        val both = person(1, 0.0) + person(1, 0.0, "call") + person(2, 90.0) + person(2, 90.0, "call")
        for ((p, v) in listOf("mic" to "call", "call" to "mic")) for (many in listOf("one", "many")) {
            val l = line(both, "profile=$p|voice=$v|samples=$many")
            assertEquals("0/4", value(l, "stored_right")); assertEquals("0/4", value(l, "stored_wrong_unknown_person")); assertEquals("4", value(l, "own_scores"))
        }
        // One recording only: its other channel is the same speech, so there is nothing to compare it with.
        assertEquals("0", value(line(both.filter { it.clip < 2 }, "profile=mic|voice=call|samples=one"), "own_scores"))
    }
}

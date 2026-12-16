package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.SpeakerLabel
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakerLabelsTest {
    @Test fun oneBased() {
        for (id in listOf("spk0", "spk_0", "speaker_0", "SPEAKER_00")) assertEquals("화자 1", SpeakerLabels.display(id))
        assertEquals("화자 2", SpeakerLabels.display("spk1"))
        val ids = listOf("spk0", "speaker_1", "other")
        assertEquals(listOf("화자 1", "화자 2", "나"), SpeakerLabels.names(ids, mapOf("other" to "나")).values.toList())
    }

    @Test fun onlyHighAndUnedited() {
        val ids = listOf("spk0", "spk1", "spk2")
        val names = SpeakerLabels.names(ids, emptyMap())
        val request = SpeakerLabels.requested(ids, names, emptySet(), true)
        assertEquals(mapOf("화자 1" to "spk0"), SpeakerLabels.requested(ids, names, ids.drop(1).toSet(), true))
        val labels = listOf(SpeakerLabel("화자 1", "나", "high"), SpeakerLabel("화자 2", "갑", "medium"),
            SpeakerLabel("화자 3", "을", "low"), SpeakerLabel("unknown", "병", "high"))
        assertEquals(mapOf("spk0" to "나"), SpeakerLabels.accepted(labels, request, emptySet(), names))
        assertEquals(emptyMap<String, String>(), SpeakerLabels.accepted(labels, request, setOf("spk0"), names))
        assertEquals(emptyMap<String, String>(), SpeakerLabels.accepted(labels, request, emptySet(), names + ("spk1" to "나")))
    }
}

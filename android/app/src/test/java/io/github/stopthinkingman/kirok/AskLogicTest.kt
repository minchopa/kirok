package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.AskMessageEntity
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.Utterance
import io.github.stopthinkingman.kirok.network.bridge.AskCitation
import io.github.stopthinkingman.kirok.ui.detail.ask.AskLogic
import org.junit.Assert.*
import org.junit.Test

class AskLogicTest {
    @Test fun limitsHistoryToThreeRecentPairs() {
        val messages = (1..8).map { i ->
            AskMessageEntity(recordingId = 3, role = if (i % 2 == 1) "user" else "assistant", text = "$i" + "가".repeat(2200))
        }
        val history = AskLogic.history(messages)
        assertEquals(6, history.size)
        assertEquals("user", history.first().role)
        assertTrue(history.first().text.startsWith("3"))
        assertTrue(history.all { it.text.length == 2000 })
    }

    @Test fun onlyMatchingQuotesWithinBoundsAreSeekable() {
        val words = listOf(Utterance(null, 51_000, 55_000, 0, 3, "금요일까지 보내 드릴게요."))
        fun checked(t: String, quote: String) = AskLogic.check(AskCitation(t, quote), words, 60_000)
        assertEquals(51_000L, checked("00:51", "금요일까지 보내드릴게요").ms)
        assertNull(checked("00:02", "금요일").ms)
        assertNull(checked("01:01", "금요일").ms)
        assertNull(checked("00:51", "월요일").ms)
        assertEquals("월요일", checked("00:51", "월요일").quote)
    }

    @Test fun everyTypeHasOfflineSuggestions() {
        RecordingType.entries.forEach { assertTrue(AskLogic.suggestions(it).isNotEmpty()) }
    }
}

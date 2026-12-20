package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.export.ExportFormatter
import io.github.stopthinkingman.kirok.data.export.ExportInput
import io.github.stopthinkingman.kirok.data.export.ExportMoment
import io.github.stopthinkingman.kirok.data.export.ExportOptions
import io.github.stopthinkingman.kirok.data.export.ExportScope
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.0: personal notes and moments stay out of share/copy/export defaults. */
class ExportPrivacyTest {
    private val note = "PERSONAL-NOTE-9f3a"
    private val momentText = "MOMENT-TEXT-8b2c"
    private val photoText = "PHOTO-TEXT-7d1e"
    private val input = ExportInput(
        title = "회의 기록",
        recordedAtMs = 1_700_000_000_000,
        durationMs = 60_000,
        typeLabel = "회의",
        summary = SummaryResult(title = "회의 기록", type = RecordingType.MEETING, summary = "요약 본문"),
        transcript = Transcript("전사 본문"),
        userNote = note,
        moments = listOf(
            ExportMoment(5_000, momentText, "p.jpg", photoText),
            ExportMoment(10_000, null, "q.jpg", photoText),
        ),
    )

    private fun assertNoPrivate(label: String, text: String) {
        listOf(note, momentText, photoText).forEach { assertFalse("$label leaks $it", text.contains(it)) }
    }

    @Test fun defaultExportsExcludeNotesAndMoments() {
        assertTrue(ExportFormatter.markdown(input).contains("요약 본문"))
        assertNoPrivate("markdown", ExportFormatter.markdown(input))
        assertNoPrivate("plain", ExportFormatter.plainText(input))
        assertNoPrivate("clean", ExportFormatter.clean(input))
    }

    @Test fun summaryOnlyMultiMarkdownAlsoExcludesThem() {
        val many = ExportFormatter.markdownMany(listOf(input), ExportOptions(scope = ExportScope.SUMMARY))
        assertTrue(many.contains("요약 본문"))
        assertNoPrivate("markdownMany", many)
    }
}

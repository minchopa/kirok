package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.export.ExportFiles
import io.github.stopthinkingman.kirok.data.export.ExportShareRules
import io.github.stopthinkingman.kirok.data.export.ExportShareRules.TextSharePlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExportShareRulesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun blankTextIsRejectedInsteadOfSendingEmptyIntent() {
        assertEquals(TextSharePlan.Empty, ExportShareRules.planTextShare("", "제목", "제목.txt"))
        assertEquals(TextSharePlan.Empty, ExportShareRules.planTextShare("   \n\t  ", "제목", "제목.txt"))
    }

    @Test
    fun shortTextSharesInlineAndTrimsTrailingWhitespaceOnly() {
        val plan = ExportShareRules.planTextShare("  첫 줄\n둘째 줄\n\n", " 회의록 ", "회의록.txt")
        assertTrue(plan is TextSharePlan.InlineText)
        plan as TextSharePlan.InlineText
        assertEquals("  첫 줄\n둘째 줄", plan.text)
        assertEquals("회의록", plan.subject)
    }

    @Test
    fun longTextFallsBackToOctetStreamTxtFileByCharOrByteLimit() {
        // 10,000 ASCII chars fits both char (10,000) and byte (24,576) limits.
        val asciiBoundary = "a".repeat(ExportShareRules.MAX_INLINE_TEXT_CHARS)
        assertTrue(ExportShareRules.planTextShare(asciiBoundary, "제목", "제목.txt") is TextSharePlan.InlineText)

        // 10,001 ASCII chars exceeds MAX_INLINE_TEXT_CHARS (10,001 bytes <= 24,576) -> file fallback.
        val overChars = "a".repeat(ExportShareRules.MAX_INLINE_TEXT_CHARS + 1)
        val charFallback = ExportShareRules.planTextShare(overChars, "긴 회의", "긴 회의.txt")
        assertTrue(charFallback is TextSharePlan.FileFallback)
        charFallback as TextSharePlan.FileFallback
        assertEquals("긴 회의.txt", charFallback.fileName)
        assertEquals("application/octet-stream", charFallback.shareMime)
        assertEquals(overChars.toByteArray(Charsets.UTF_8).size, charFallback.bytes.size)

        // 8,192 Korean chars = 24,576 UTF-8 bytes (fits both limits).
        val koreanBoundary = "가".repeat(8_192)
        assertTrue(ExportShareRules.planTextShare(koreanBoundary, "요약", "요약.txt") is TextSharePlan.InlineText)

        // 8,193 Korean chars = 24,579 UTF-8 bytes (under char cap, over byte cap) -> file fallback.
        val overBytes = "가".repeat(8_193)
        val byteFallback = ExportShareRules.planTextShare(overBytes, "긴 통화", "긴 통화.txt")
        assertTrue(byteFallback is TextSharePlan.FileFallback)
        byteFallback as TextSharePlan.FileFallback
        assertEquals("긴 통화.txt", byteFallback.fileName)
        assertEquals("application/octet-stream", byteFallback.shareMime)
    }

    @Test
    fun shareFileMimeMatchesExtensionAndAvoidsKakaoIncompatibleMimes() {
        assertEquals("image/png", ExportShareRules.shareFileMime("마인드맵.png", "image/png"))
        assertEquals("image/png", ExportShareRules.shareFileMime("마인드맵.PNG", "application/octet-stream"))
        assertEquals("application/pdf", ExportShareRules.shareFileMime("회의.pdf", "application/pdf"))
        assertEquals("application/zip", ExportShareRules.shareFileMime("회의.zip", "application/zip"))

        // Text/document attachments use application/octet-stream so KakaoTalk routes them as file attachments.
        assertEquals("application/octet-stream", ExportShareRules.shareFileMime("회의.md", "text/markdown"))
        assertEquals("application/octet-stream", ExportShareRules.shareFileMime("회의.srt", "application/x-subrip"))
        assertEquals("application/octet-stream", ExportShareRules.shareFileMime("회의.txt", "text/plain"))

        // Wildcard / unknown MIME safely falls back to application/octet-stream.
        assertEquals("application/octet-stream", ExportShareRules.shareFileMime("data.bin", "*/*"))
        assertEquals("application/octet-stream", ExportShareRules.shareFileMime("data.bin", ""))
        assertEquals("application/json", ExportShareRules.shareFileMime("data.json", "application/json; charset=utf-8"))
    }

    @Test
    fun sanitizedFileNamePreventsPathTraversalAndKeepsExtension() {
        assertEquals("회의록.pdf", ExportShareRules.sanitizedFileName("../../회의록.pdf"))
        assertEquals("녹음.txt", ExportShareRules.sanitizedFileName("   ", "txt"))
        assertEquals("녹음.md", ExportShareRules.sanitizedFileName("...", "md"))
        assertEquals("a b.srt", ExportShareRules.sanitizedFileName("a:b.srt", "srt"))
        assertEquals("noext.md", ExportShareRules.sanitizedFileName("noext", "md"))
    }

    @Test
    fun writeUniqueCreatesCleanDisplayNameInIsolatedSubdirAndCleanupRemovesExpired() {
        val root = tmp.newFolder("exports")
        val f1 = ExportFiles.writeUniqueIn(root, "김팀장과의 통화.md", "# test".toByteArray())
        val f2 = ExportFiles.writeUniqueIn(root, "김팀장과의 통화.md", "# test2".toByteArray())

        // Exact clean filename (no timestamp prefix) and distinct parent directories.
        assertEquals("김팀장과의 통화.md", f1.name)
        assertEquals("김팀장과의 통화.md", f2.name)
        assertTrue(f1.parentFile != f2.parentFile)
        assertEquals(root, f1.parentFile?.parentFile)
        assertEquals("# test", f1.readText())
        assertEquals("# test2", f2.readText())

        // Also put a legacy flat file in root.
        val oldFlat = File(root, "old.txt").apply { writeText("old") }
        val now = 100L * 60 * 60 * 1000L
        val oldTs = now - (25L * 60 * 60 * 1000L)
        val freshTs = now - (1L * 60 * 60 * 1000L)

        f1.setLastModified(oldTs)
        f1.parentFile!!.setLastModified(oldTs)
        oldFlat.setLastModified(oldTs)
        f2.setLastModified(freshTs)
        f2.parentFile!!.setLastModified(freshTs)

        ExportFiles.cleanupDir(root, nowMs = now)

        assertFalse(f1.exists())
        assertFalse(f1.parentFile!!.exists())
        assertFalse(oldFlat.exists())
        assertTrue(f2.exists())
    }
}

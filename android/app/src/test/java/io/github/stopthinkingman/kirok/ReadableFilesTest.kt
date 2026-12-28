package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.library.DocLine
import io.github.stopthinkingman.kirok.data.library.LibraryDoc
import io.github.stopthinkingman.kirok.data.library.LibraryJson
import io.github.stopthinkingman.kirok.data.library.ReadableMarkdown
import io.github.stopthinkingman.kirok.data.library.ReadableNames
import io.github.stopthinkingman.kirok.data.library.ViewerFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadableFilesTest {
    private val at = "2026-12-28T14:30:00+09:00"
    private val evil = "</script><script>alert(1)</script><img src=x onerror=alert(1)> & \u2028 [x](javascript:alert(1)) `a` \u202Etxt"

    @Test fun namesAreSafeEverywhere() {
        val id = "abcdef0123456789abcdef0123456789"
        assertEquals("2026-12-28 1430 주간 회의 [abcdef01]", ReadableNames.base(at, "주간 회의", id.take(8)))
        for (t in listOf("../../etc/passwd", "a\\b:c*?\"<>|d", "..", " . ", "", "CON", "\u202Egnp.exe", "줄\n바꿈\u0000\u2028", "가".repeat(300), "😀".repeat(200), "\uD83D", "50% #1")) {
            val n = ReadableNames.base(at, t, id.take(8))
            assertTrue(n, n.startsWith("2026-12-28 1430 ") && n.endsWith(" [abcdef01]"))
            assertTrue(n, (n + ".html").toByteArray().size <= 150)
            assertFalse(n, n.any { it in "/\\:*?\"<>|#%\u202E\u2028" || it.isISOControl() || it == '\uFFFD' })
            assertFalse(n, "  " in n)
        }
        assertEquals("2026-12-28 1430 녹음 [abcdef01]", ReadableNames.base(at, "...", id.take(8)))
    }

    @Test fun noTwoNamesAreTheSame() {
        val docs = listOf("ab", "cd", "ef").map { Triple("abcdef01${it.repeat(12)}", at, if (it == "ab") "Memo" else "MEMO") }
        val names = ReadableNames.assign(docs)
        assertEquals(3, names.values.map { it.lowercase() }.toSet().size)
        assertEquals(names, ReadableNames.assign(docs.reversed()))
    }

    @Test fun markdownHoldsOnlyText() {
        val d = DocSamples.doc(evil).copy(
            note = "- 목록 **굵게**\n# 제목 아님\n1. 하나\n    <b>코드</b>\n$evil", tags = listOf("a](b)"), transcript = listOf(DocLine(0, "<i>", evil)),
        )
        val md = ReadableMarkdown.render(d)
        assertFalse(md, Regex("<[a-zA-Z/]").containsMatchIn(md))
        assertFalse(md, Regex("(?<!\\\\)\\]\\(").containsMatchIn(md))
        assertFalse(md, md.contains('\u202E') || md.contains('\u2028'))
        assertTrue(md, "- 목록 **굵게**\n" in md && "\n\\# 제목 아님" in md && "\n1\\. 하나" in md)
        assertFalse(md, "://" in ReadableMarkdown.inline("https://example.com"))
        assertFalse(md.startsWith("---"))
    }

    @Test fun markdownIsComplete() {
        val md = ReadableMarkdown.render(DocSamples.doc())
        for (part in listOf("# 주간 회의", "2026년 12월 28일 14:30", "태그: 업무, 예산", "- [ ] 보고서 쓰기 (하늘, 금요일)", "- 점검 · 2026-12-30 15:00 ~ 16:00 · 3층", "메모 한 줄", "\\[00:00\\] **화자 1** 안녕하세요"))
            assertTrue("$part\n$md", part in md)
    }

    private val small = ViewerFiles("<!doctype html><html lang=\"ko\"><head><link rel=\"stylesheet\" href=\"viewer.css\"></head><body><div id=\"app\"></div><script src=\"viewer.js\"></script></body></html>", "let a = '\$1 \\\\';\r\n", "a{}")

    @Test fun nothingInTheDataRuns() {
        val d = DocSamples.doc(evil).copy(note = evil)
        for (page in listOf(small.doc(d), small.index(listOf(d.item().copy(file = "a.html", md = "a.md")), at))) {
            assertEquals(2, Regex("<script").findAll(page).count())
            assertEquals(2, Regex("</script").findAll(page).count())
            assertFalse("<img" in page || "src=\"viewer.js\"" in page || "\u2028" in page || "stylesheet" in page)
            val js = page.substringAfterLast("<script>").substringBefore("</script>")
            assertTrue("script-src '${ViewerFiles.hash(js)}'" in page)
            assertTrue("style-src '${ViewerFiles.hash(page.substringAfter("<style>").substringBefore("</style>"))}'" in page)
            assertTrue(page.indexOf("Content-Security-Policy") < page.indexOf("<style>"))
        }
        val data = small.doc(d).substringAfter("id=\"kirok-data\">").substringBefore("</script>")
        val back = LibraryJson.decodeFromJsonElement(LibraryDoc.serializer(), Json.parseToJsonElement(data).jsonObject.getValue("doc"))
        assertEquals(d, back)
    }

    @Test fun aViewerThatClosesItsElementIsRefused() {
        for ((js, css) in listOf("'</script>'" to "", "" to "</STYLE>")) {
            assertNotNull(runCatching { ViewerFiles("<html><body></body></html>", js, css) }.exceptionOrNull())
        }
    }
}
